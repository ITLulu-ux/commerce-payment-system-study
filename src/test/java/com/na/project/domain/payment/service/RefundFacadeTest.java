package com.na.project.domain.payment.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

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

@ExtendWith(MockitoExtension.class)
class RefundFacadeTest {

	private static final Long MEMBER_ID = 1L;
	private static final Long ORDER_ID = 10L;
	private static final String PAYMENT_ID = "pay_test";
	private static final String REASON = "단순 변심";

	@Mock
	PaymentService paymentService;
	@Mock
	RefundCommandService refundCommandService;
	@Mock
	PaymentGateway paymentGateway;
	@Mock
	OrderPaymentPort orderPaymentPort;
	@InjectMocks
	RefundFacade refundFacade;

	private Payment payment;
	private final PaymentCancelRequest request = new PaymentCancelRequest(REASON);

	@BeforeEach
	void setUp() {
		payment = Payment.create(ORDER_ID, 5000);
		ReflectionTestUtils.setField(payment, "id", 100L);
		ReflectionTestUtils.setField(payment, "portonePaymentId", PAYMENT_ID);
		ReflectionTestUtils.setField(payment, "status", PaymentStatus.PAID);
	}

	// 주문 정보 가짜: memberId()만 돌려준다
	private OrderPaymentInfo orderOwnedBy(Long memberId) {
		OrderPaymentInfo info = mock(OrderPaymentInfo.class);
		given(info.memberId()).willReturn(memberId);
		return info;
	}

	private void givenPaymentAndOwner(Long ownerId) {
		OrderPaymentInfo info = orderOwnedBy(ownerId);
		given(paymentService.findByPortonePaymentId(PAYMENT_ID)).willReturn(payment);
		given(orderPaymentPort.getPaymentInfo(ORDER_ID)).willReturn(info);
	}

	@Test
	@DisplayName("환불 성공: 취소대기 기록 → PG 취소 → DB 반영 순서로 진행하고 REFUNDED를 돌려준다")
	void cancel_success() {
		givenPaymentAndOwner(MEMBER_ID);
		given(refundCommandService.completeRefund(100L, REASON)).willReturn(Refund.create(payment, REASON));

		PaymentCancelResponse response = refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request);

		assertThat(response.status()).isEqualTo("REFUNDED");
		assertThat(response.orderId()).isEqualTo(ORDER_ID);
		assertThat(response.totalAmount()).isEqualTo(5000);
		// 우리 DB(취소대기)를 먼저, 되돌릴 수 없는 PG 취소를 그다음에 한다
		InOrder inOrder = inOrder(refundCommandService, paymentGateway);
		inOrder.verify(refundCommandService).startRefund(100L);
		inOrder.verify(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());
		inOrder.verify(refundCommandService).completeRefund(100L, REASON);
	}

	@Test
	@DisplayName("다른 회원의 결제면 403이고 PG를 호출하지 않는다")
	void cancel_notOwner() {
		givenPaymentAndOwner(999L);

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.FORBIDDEN_PAYMENT);

		verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
	}

	@Test
	@DisplayName("이미 환불된 결제면 409이고 PG를 호출하지 않는다")
	void cancel_alreadyRefunded() {
		ReflectionTestUtils.setField(payment, "status", PaymentStatus.REFUNDED);
		givenPaymentAndOwner(MEMBER_ID);

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);

		verify(refundCommandService, never()).startRefund(any());
		verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
	}

	@Test
	@DisplayName("PG 타임아웃이면 PG_COMMUNICATION_ERROR이고 취소대기(REFUND_PENDING)를 유지한다")
	void cancel_pgTimeout() {
		givenPaymentAndOwner(MEMBER_ID);
		willThrow(new ResourceAccessException("timeout"))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.PG_COMMUNICATION_ERROR);

		verify(refundCommandService).startRefund(100L);
		verify(refundCommandService, never()).completeRefund(100L, REASON);
		verify(refundCommandService, never()).revertRefund(any()); // 결과를 모르므로 되돌리지 않는다
	}

	@Test
	@DisplayName("PG가 5xx를 돌려줘도 PG_COMMUNICATION_ERROR이고 취소대기를 유지한다")
	void cancel_pgServerError() {
		givenPaymentAndOwner(MEMBER_ID);
		willThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.PG_COMMUNICATION_ERROR);

		verify(refundCommandService, never()).completeRefund(100L, REASON);
		verify(refundCommandService, never()).revertRefund(any());
	}

	@Test
	@DisplayName("PG가 4xx로 확실히 거절하면 PG_COMMUNICATION_ERROR이고 PAID로 되돌린다(보상)")
	void cancel_pgClientError() {
		givenPaymentAndOwner(MEMBER_ID);
		willThrow(new HttpClientErrorException(HttpStatus.BAD_REQUEST))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.PG_COMMUNICATION_ERROR);

		verify(refundCommandService, never()).completeRefund(100L, REASON);
		verify(refundCommandService).revertRefund(100L);
	}

	@Test
	@DisplayName("PG 취소는 성공했는데 DB 반영이 실패하면 예외를 그대로 던진다")
	void cancel_dbFailureAfterPgCancel() {
		givenPaymentAndOwner(MEMBER_ID);
		given(refundCommandService.completeRefund(100L, REASON))
			.willThrow(new IllegalStateException("db error"));

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(IllegalStateException.class);

		verify(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());
		verify(refundCommandService, never()).revertRefund(any()); // 돈은 돌려줬으므로 PAID로 되돌리면 안 된다
	}

	private HttpClientErrorException conflict(String body) {
		return HttpClientErrorException.create(HttpStatus.CONFLICT, "Conflict", HttpHeaders.EMPTY,
			body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
	}

	@Test
	@DisplayName("PG에서 이미 취소된 결제(409)면 예외 없이 DB 반영까지 진행한다")
	void cancel_alreadyCancelledAtPg() {
		givenPaymentAndOwner(MEMBER_ID);
		given(refundCommandService.completeRefund(100L, REASON)).willReturn(Refund.create(payment, REASON));
		willThrow(conflict("{\"type\":\"PAYMENT_ALREADY_CANCELLED\",\"message\":\"이미 취소된 결제입니다.\"}"))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		PaymentCancelResponse response = refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request);

		assertThat(response.status()).isEqualTo("REFUNDED");
		verify(refundCommandService).completeRefund(100L, REASON);
	}

	@Test
	@DisplayName("PG가 처리 중 409를 돌려주면 PG_COMMUNICATION_ERROR이고 취소대기를 유지한다")
	void cancel_pgOutstandingRequest() {
		givenPaymentAndOwner(MEMBER_ID);
		willThrow(conflict("{\"type\":\"IDEMPOTENCY_OUTSTANDING_REQUEST\"}"))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.PG_COMMUNICATION_ERROR);

		verify(refundCommandService, never()).completeRefund(100L, REASON);
		verify(refundCommandService, never()).revertRefund(any());
	}

	@Test
	@DisplayName("취소대기(REFUND_PENDING) 결제 재요청: 취소대기를 다시 기록하지 않고 PG 취소부터 다시 시도한다")
	void cancel_retryFromRefundPending() {
		ReflectionTestUtils.setField(payment, "status", PaymentStatus.REFUND_PENDING);
		givenPaymentAndOwner(MEMBER_ID);
		given(refundCommandService.completeRefund(100L, REASON)).willReturn(Refund.create(payment, REASON));
		// 이전 요청에서 PG 취소는 이미 성공했지만 응답을 못 받은 상황
		willThrow(conflict("{\"type\":\"PAYMENT_ALREADY_CANCELLED\"}"))
			.given(paymentGateway).cancelPayment(eq(PAYMENT_ID), eq(REASON), anyString());

		PaymentCancelResponse response = refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request);

		assertThat(response.status()).isEqualTo("REFUNDED");
		verify(refundCommandService, never()).startRefund(any());
		verify(refundCommandService).completeRefund(100L, REASON);
	}

	@Test
	@DisplayName("동시 환불 요청에서 늦은 쪽: 취소대기 기록에 실패하면 409이고 PG를 호출하지 않는다")
	void cancel_concurrentRequest_loser() {
		givenPaymentAndOwner(MEMBER_ID);
		willThrow(new CustomException(ErrorCode.INVALID_PAYMENT_STATUS))
			.given(refundCommandService).startRefund(100L);

		assertThatThrownBy(() -> refundFacade.cancel(MEMBER_ID, PAYMENT_ID, request))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);

		verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
	}
}
