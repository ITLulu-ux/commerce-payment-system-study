package com.na.project.domain.payment.service;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import com.na.project.domain.payment.dto.PaymentCancelRequest;
import com.na.project.domain.payment.dto.PaymentCancelResponse;
import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.entity.Refund;
import com.na.project.domain.payment.port.OrderPaymentInfo;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.port.PaymentGateway;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 환불 흐름 (취소대기 적용)
 * 1. 우리 DB 먼저: PAID → REFUND_PENDING 커밋
 * 2. PG 취소 (트랜잭션 밖)
 * 3. 결과에 따라
 *    - 성공 / 이미 취소됨 → REFUNDED + 환불 이력 + 주문 취소·재고 복구
 *    - 확실한 거절(4xx)   → PAID로 되돌림 (보상)
 *    - 결과 모름(타임아웃, 5xx, 처리 중) → REFUND_PENDING 유지, 재요청으로 마무리
 *
 * PG 취소는 되돌릴 수 없으므로 맨 뒤에 둔다. 우리 DB는 되돌릴 수 있으므로 먼저 기록한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefundFacade {

	// PortOne 취소 API 409 응답의 type (PaymentAlreadyCancelledError)
	// TODO: PortOne 409 응답의 실제 type 값 확인
	private static final String PG_ALREADY_CANCELLED = "PAYMENT_ALREADY_CANCELLED";

	private final PaymentService paymentService;
	private final RefundCommandService refundCommandService;
	private final PaymentGateway paymentGateway;
	private final OrderPaymentPort orderPaymentPort;

	// 트랜잭션을 걸지 않는다: 각 DB 단계는 RefundCommandService에서 따로 커밋하고, PG는 그 사이에 호출한다
	public PaymentCancelResponse cancel(Long memberId, String portonePaymentId, PaymentCancelRequest request) {
		// 1. 결제 조회 (없으면 404)
		Payment payment = paymentService.findByPortonePaymentId(portonePaymentId);

		// 2. 본인 결제인지 확인 (아니면 403)
		OrderPaymentInfo order = orderPaymentPort.getPaymentInfo(payment.getOrderId());
		if (!order.memberId().equals(memberId)) {
			throw new CustomException(ErrorCode.FORBIDDEN_PAYMENT);
		}

		// 3. 취소대기 기록
		//    - PAID: 새 환불 요청 → REFUND_PENDING으로 바꾸고 커밋 (동시 요청은 조건부 UPDATE로 하나만 통과)
		//    - REFUND_PENDING: 이전 요청의 PG 결과를 모르는 상태 → 재요청으로 보고 PG 취소를 다시 시도
		//    - 그 외: 409
		if (payment.getStatus() == PaymentStatus.PAID) {
			refundCommandService.startRefund(payment.getId());
		} else if (payment.getStatus() != PaymentStatus.REFUND_PENDING) {
			throw new CustomException(ErrorCode.INVALID_PAYMENT_STATUS);
		}

		// 4. PG 취소. 같은 요청 안에서 재시도해도 같은 키를 쓰도록 한 번만 생성
		//    (PortOne은 서로 다른 요청에 같은 멱등 키를 쓰지 말라고 하므로 요청마다 새로 만든다)
		String idempotencyKey = UUID.randomUUID().toString();
		try {
			paymentGateway.cancelPayment(portonePaymentId, request.cancelReason(), idempotencyKey);
		} catch (HttpClientErrorException e) {
			// PortOneClient는 4xx를 HttpClientErrorException 그대로 던진다
			if (isAlreadyCancelled(e)) {
				// PG에서는 이미 환불됨 (이전 요청이 성공했지만 응답을 못 받은 경우 등) → 5번으로 진행해 DB를 맞춘다
				log.warn("PG에서 이미 취소된 결제, DB만 반영: portonePaymentId={}", portonePaymentId);
			} else if (e.getStatusCode().value() == 409) {
				// 다른 취소 요청이 PG에서 처리 중 등 → 결과를 모르므로 취소대기 유지
				log.warn("PG 취소 충돌(처리 중 가능), REFUND_PENDING 유지: portonePaymentId={}, body={}",
					portonePaymentId, e.getResponseBodyAsString());
				throw new CustomException(ErrorCode.PG_COMMUNICATION_ERROR);
			} else {
				// PG가 취소를 확실히 거절 → 돈은 그대로이므로 PAID로 되돌린다 (보상)
				log.error("PG 취소 거절, PAID로 되돌림: portonePaymentId={}, status={}, body={}",
					portonePaymentId, e.getStatusCode(), e.getResponseBodyAsString(), e);
				refundCommandService.revertRefund(payment.getId());
				throw new CustomException(ErrorCode.PG_COMMUNICATION_ERROR);
			}
		} catch (RestClientException e) {
			// 타임아웃(3회 재시도 후), 5xx 등 → 취소됐는지 알 수 없으므로 REFUND_PENDING 유지
			// 사용자가 다시 요청하면 3번의 REFUND_PENDING 경로로 PG 취소를 다시 시도한다
			log.error("PG 취소 통신 오류, REFUND_PENDING 유지: portonePaymentId={}", portonePaymentId, e);
			throw new CustomException(ErrorCode.PG_COMMUNICATION_ERROR);
		}

		// 5. PG 취소 확인 → DB 반영 (REFUNDED, 환불 이력, 주문 취소·재고 복구)
		// 취소 웹훅(Transaction.Cancelled)은 기록만 하고 결제 상태를 바꾸지 않음(A안, 12/2 결정)
		Refund refund;
		try {
			refund = refundCommandService.completeRefund(payment.getId(), request.cancelReason());
		} catch (RuntimeException e) {
			// 돈은 이미 돌려줬는데 DB 반영 실패 → REFUND_PENDING으로 남아 있으므로 재요청 시 "이미 취소됨" 경로로 마무리된다
			log.error("PG 취소는 성공했으나 DB 반영 실패, REFUND_PENDING 유지: portonePaymentId={}", portonePaymentId, e);
			throw e;
		}

		return PaymentCancelResponse.of(payment, refund);
	}

	// PortOne 취소 API의 409 PaymentAlreadyCancelledError 판별
	private boolean isAlreadyCancelled(HttpClientErrorException e) {
		return e.getStatusCode().value() == 409
			&& e.getResponseBodyAsString().contains(PG_ALREADY_CANCELLED);
	}
}
