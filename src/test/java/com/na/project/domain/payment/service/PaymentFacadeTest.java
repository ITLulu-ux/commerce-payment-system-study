package com.na.project.domain.payment.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.na.project.domain.payment.dto.PaymentConfirmRequest;
import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.port.OrderPaymentInfo;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.port.PaymentGateway;
import com.na.project.domain.payment.port.PaymentGatewayResponse;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpClientErrorException;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;


/**
 * PaymentFacade 단위 테스트.
 * 주문(OrderPaymentPort)과 PortOne(PaymentGateway)을 가짜로 바꿔서
 * Order 구현체, DB, 실제 PortOne 없이 확정 흐름의 분기만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class PaymentFacadeTest {

    private static final Long PAYMENT_ID = 1L;
    private static final Long ORDER_ID = 10L;
    private static final Long MEMBER_ID = 100L;
    private static final int AMOUNT = 1000;

    @Mock
    private PaymentService paymentService;
    @Mock
    private PaymentCommandService paymentCommandService;
    @Mock
    private PaymentGateway paymentGateway;
    @Mock
    private OrderPaymentPort orderPaymentPort;

    @InjectMocks
    private PaymentFacade paymentFacade;

    private Payment payment;
    private String portonePaymentId;

    @BeforeEach
    void setUp() {
        payment = Payment.create(ORDER_ID, AMOUNT);
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID); // DB 저장 없이 id 채우기
        portonePaymentId = payment.getPortonePaymentId();
    }

    // 확정 직전 주문 상태 재확인(5번)에서 쓰는 주문 정보
    private void givenOrderStatus(String status) {
        given(orderPaymentPort.getPaymentInfo(ORDER_ID))
                .willReturn(new OrderPaymentInfo(ORDER_ID, MEMBER_ID, AMOUNT, status));
    }

    @Test
    @DisplayName("PG 결제 완료 + 금액 일치 → 확정 처리, PG 취소는 하지 않음")
    void confirmPayment_success() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        givenOrderStatus("PENDING_PAYMENT");

        paymentFacade.confirmPayment(portonePaymentId);

        verify(paymentCommandService).approve(PAYMENT_ID, ORDER_ID);
        verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
        verify(paymentCommandService, never()).fail(any(), any());
    }

    @Test
    @DisplayName("이미 처리된 결제 → INVALID_PAYMENT_STATUS, PG 조회도 하지 않음")
    void confirmPayment_alreadyProcessed() {
        ReflectionTestUtils.setField(payment, "status", PaymentStatus.PAID);
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);

        verify(paymentGateway, never()).getPayment(anyString());
    }

    @Test
    @DisplayName("PG 결제 실패(잔액부족 등) → 결제 FAILED, PAYMENT_NOT_PAID")
    void confirmPayment_pgNotPaid() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "FAILED", AMOUNT));

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.PAYMENT_NOT_PAID);

        verify(paymentCommandService).fail(PAYMENT_ID, ORDER_ID);
        verify(paymentCommandService, never()).approve(any(), any());
    }

    @Test
    @DisplayName("금액 불일치 → PG 취소 + 결제 FAILED, AMOUNT_MISMATCH")
    void confirmPayment_amountMismatch() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", 500)); // DB는 1000

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.AMOUNT_MISMATCH);

        verify(paymentGateway).cancelPayment(eq(portonePaymentId), anyString(), anyString());
        verify(paymentCommandService).fail(PAYMENT_ID, ORDER_ID);
        verify(paymentCommandService, never()).approve(any(), any());
    }

    @Test
    @DisplayName("PG 결제 후 서버 처리 실패 → 보상 취소(PG 취소) + 결제 FAILED")
    void confirmPayment_serverFailure_compensate() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        givenOrderStatus("PENDING_PAYMENT");
        willThrow(new RuntimeException("주문 상태 변경 실패"))
                .given(paymentCommandService).approve(PAYMENT_ID, ORDER_ID);

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(RuntimeException.class);

        verify(paymentGateway).cancelPayment(eq(portonePaymentId), anyString(), anyString());
        verify(paymentCommandService).fail(PAYMENT_ID, ORDER_ID);
    }

    @Test
    @DisplayName("다른 회원의 주문 결제 확정 시도 → FORBIDDEN_PAYMENT, 확정 로직 진입 안 함")
    void confirm_otherMember_forbidden() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(orderPaymentPort.getPaymentInfo(ORDER_ID))
                .willReturn(new OrderPaymentInfo(ORDER_ID, MEMBER_ID, AMOUNT, "PENDING"));

        Long otherMemberId = 999L;
        PaymentConfirmRequest request = new PaymentConfirmRequest(ORDER_ID, portonePaymentId);

        assertThatThrownBy(() -> paymentFacade.confirm(otherMemberId, request))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.FORBIDDEN_PAYMENT);

        verify(paymentGateway, never()).getPayment(anyString());
    }

    @Test
    @DisplayName("PortOne 조회 타임아웃 → PG_COMMUNICATION_ERROR, 상태 변경 없음(재시도 가능)")
    void confirmPayment_pgTimeout_keepInProgress() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willThrow(new ResourceAccessException("Read timed out"));

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.PG_COMMUNICATION_ERROR);

        verify(paymentCommandService, never()).fail(any(), any());
        verify(paymentCommandService, never()).approve(any(), any());
    }

    @Test
    @DisplayName("PortOne에 결제 내역 없음(404) → PAYMENT_NOT_FOUND, 상태 변경 없음")
    void confirmPayment_pgNotFound_keepInProgress() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId)).willThrow(
                HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", new HttpHeaders(), null, null));

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.PAYMENT_NOT_FOUND);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.IN_PROGRESS);
        verify(paymentCommandService, never()).fail(any(), any());
        verify(paymentCommandService, never()).approve(any(), any());
        verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("결제창에 있는 동안 주문이 취소됨 → PG 취소 + 결제 FAILED, ORDER_ALREADY_CANCELLED, 확정 안 함")
    void confirmPayment_orderCancelled_cancelPg() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        givenOrderStatus("CANCELLED");

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.ORDER_ALREADY_CANCELLED);

        verify(paymentGateway).cancelPayment(eq(portonePaymentId), anyString(), anyString());
        verify(paymentCommandService).fail(PAYMENT_ID, ORDER_ID);
        verify(paymentCommandService, never()).approve(any(), any());
    }

    @Test
    @DisplayName("확정 중 주문 상태 변경 실패(CustomException) → 보상 취소(PG 취소) + 결제 FAILED")
    void confirmPayment_orderStatusChangeFails_compensate() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        givenOrderStatus("PENDING_PAYMENT"); // 확인 직후 주문이 취소되는 경쟁 상황을 가정
        willThrow(new CustomException(ErrorCode.INVALID_ORDER_STATUS))
                .given(paymentCommandService).approve(PAYMENT_ID, ORDER_ID);

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.INVALID_ORDER_STATUS);

        verify(paymentGateway).cancelPayment(eq(portonePaymentId), anyString(), anyString());
        verify(paymentCommandService).fail(PAYMENT_ID, ORDER_ID);
    }

    @Test
    @DisplayName("다른 요청이 먼저 확정함(INVALID_PAYMENT_STATUS) → 정상 상황이므로 보상 취소하지 않음")
    void confirmPayment_alreadyConfirmedByOther_noCompensation() {
        given(paymentService.findByPortonePaymentId(portonePaymentId)).willReturn(payment);
        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        givenOrderStatus("PENDING_PAYMENT");
        willThrow(new CustomException(ErrorCode.INVALID_PAYMENT_STATUS))
                .given(paymentCommandService).approve(PAYMENT_ID, ORDER_ID);

        assertThatThrownBy(() -> paymentFacade.confirmPayment(portonePaymentId))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);

        verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
        verify(paymentCommandService, never()).fail(any(), any());
    }
}
