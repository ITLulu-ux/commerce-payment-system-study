package com.na.project.domain.payment.service;

import java.util.UUID;

import org.springframework.stereotype.Service;

import com.na.project.domain.payment.dto.PaymentConfirmRequest;
import com.na.project.domain.payment.dto.PaymentConfirmResponse;
import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.port.OrderPaymentInfo;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.port.PaymentGateway;
import com.na.project.domain.payment.port.PaymentGatewayResponse;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.HttpClientErrorException;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentFacade {

    private static final String PG_STATUS_PAID = "PAID";
    // OrderPaymentInfo.status()는 주문 enum 이름(String). 결제는 주문 enum에 직접 의존하지 않는다
    private static final String ORDER_STATUS_CANCELLED = "CANCELLED";

    private final PaymentService paymentService;
    private final PaymentCommandService paymentCommandService;
    private final PaymentGateway paymentGateway;
    private final OrderPaymentPort orderPaymentPort;

    /**
     * Confirm API용: 본인 확인 후 공통 확정 로직 호출
     */
    public PaymentConfirmResponse confirm(Long memberId, PaymentConfirmRequest request) {
        Payment payment = paymentService.findByPortonePaymentId(request.portonePaymentId());

        // 요청한 주문과 결제가 같은 짝인지 확인
        if (!payment.getOrderId().equals(request.orderId())) {
            throw new CustomException(ErrorCode.PAYMENT_NOT_FOUND);
        }

        // 본인 주문인지 확인
        OrderPaymentInfo order = orderPaymentPort.getPaymentInfo(payment.getOrderId());
        if (!order.memberId().equals(memberId)) {
            throw new CustomException(ErrorCode.FORBIDDEN_PAYMENT);
        }

        return confirmPayment(request.portonePaymentId());
    }

    /**
     * 공통 확정 로직. Confirm API와 웹훅이 함께 사용한다.
     * 이미 처리된 결제면 INVALID_PAYMENT_STATUS를 던지므로, 웹훅에서는 이 예외를 무시하면 된다.
     */
    public PaymentConfirmResponse confirmPayment(String portonePaymentId) {
        Payment payment = paymentService.findByPortonePaymentId(portonePaymentId);
        Long paymentId = payment.getId();
        Long orderId = payment.getOrderId();

        // 1. 이미 처리된 결제면 PG 조회 자체를 하지 않음
        if (payment.getStatus() != PaymentStatus.IN_PROGRESS) {
            throw new CustomException(ErrorCode.INVALID_PAYMENT_STATUS);
        }

        // 2. PortOne에 직접 조회 (트랜잭션 밖). 클라이언트·웹훅 본문은 믿지 않음
        PaymentGatewayResponse pg;
        try {
            pg = paymentGateway.getPayment(portonePaymentId);
        } catch (HttpClientErrorException.NotFound e) {
            // PortOne에 결제 내역 없음 = 아직 결제창에서 결제하지 않음 → 상태를 바꾸지 않는다
            log.warn("PortOne에 결제 내역 없음, IN_PROGRESS 유지: portonePaymentId={}", portonePaymentId);
            throw new CustomException(ErrorCode.PAYMENT_NOT_FOUND);
        } catch (RestClientException e) {
            // 타임아웃·통신 오류는 "실패"가 아니라 "모름" → 상태를 바꾸지 않고 재시도 가능하게 둔다
            log.warn("PortOne 결제 조회 실패, IN_PROGRESS 유지: portonePaymentId={}", portonePaymentId, e);
            throw new CustomException(ErrorCode.PG_COMMUNICATION_ERROR);
        }

        // 3. PG 결제 자체가 실패 (예: 잔액부족)
        if (!PG_STATUS_PAID.equals(pg.status())) {
            paymentCommandService.fail(paymentId, orderId);
            throw new CustomException(ErrorCode.PAYMENT_NOT_PAID);
        }

        // 4. 금액 불일치: 돈은 빠졌으므로 PG 취소 후 FAILED
        if (pg.totalAmount() != payment.getTotalAmount()) {
            log.error("결제 금액 불일치: portonePaymentId={}, db={}, pg={}",
                    portonePaymentId, payment.getTotalAmount(), pg.totalAmount());
            paymentGateway.cancelPayment(portonePaymentId, "결제 금액 불일치", UUID.randomUUID().toString());
            paymentCommandService.fail(paymentId, orderId);
            throw new CustomException(ErrorCode.AMOUNT_MISMATCH);
        }

        // 5. 주문 상태 재확인: 결제창에 있는 동안 사용자가 주문을 취소했을 수 있다
        //    돈은 빠졌는데 받을 주문이 없으므로 PG 취소 후 FAILED (주문은 이미 취소·재고 복구됨)
        OrderPaymentInfo order = orderPaymentPort.getPaymentInfo(orderId);
        if (ORDER_STATUS_CANCELLED.equals(order.status())) {
            log.warn("취소된 주문에 결제 완료 도착, PG 결제 취소: portonePaymentId={}, orderId={}", portonePaymentId, orderId);
            paymentGateway.cancelPayment(portonePaymentId, "취소된 주문의 결제 자동 취소", UUID.randomUUID().toString());
            paymentCommandService.fail(paymentId, orderId);
            throw new CustomException(ErrorCode.ORDER_ALREADY_CANCELLED);
        }

        // 6. 확정 (조건부 업데이트). 동시에 온 요청 중 늦은 쪽은 INVALID_PAYMENT_STATUS
        try {
            paymentCommandService.approve(paymentId, orderId);
        } catch (CustomException e) {
            // 이미 다른 요청이 확정함 → 정상 상황이므로 보상하지 않는다
            if (e.getErrorCode() == ErrorCode.INVALID_PAYMENT_STATUS) {
                throw e;
            }
            // 그 외(주문 상태 변경 실패 등. 5번 확인 직후 주문이 취소된 경우 포함) → 보상 취소
            compensate(portonePaymentId, paymentId, orderId, e);
            throw e;
        } catch (RuntimeException e) {
            compensate(portonePaymentId, paymentId, orderId, e);
            throw e;
        }

        Payment confirmed = paymentService.findByPortonePaymentId(portonePaymentId);
        return new PaymentConfirmResponse(
                confirmed.getPortonePaymentId(),
                confirmed.getOrderId(),
                confirmed.getTotalAmount(),
                confirmed.getStatus().name(),
                confirmed.getPaidAt()
        );
    }

    // 7. PG 결제는 됐는데 서버 처리 실패 → 보상 취소 (의사결정 4번)
    private void compensate(String portonePaymentId, Long paymentId, Long orderId, RuntimeException cause) {
        log.error("결제 확정 중 서버 처리 실패, PG 결제 취소 시도: portonePaymentId={}", portonePaymentId, cause);
        paymentGateway.cancelPayment(portonePaymentId, "서버 처리 실패로 인한 자동 취소", UUID.randomUUID().toString());
        paymentCommandService.fail(paymentId, orderId);
    }
}