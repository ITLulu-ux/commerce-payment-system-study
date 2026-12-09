package com.na.project.domain.payment.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;
import static org.mockito.Mockito.*;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.entity.Refund;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.repository.PaymentRepository;
import com.na.project.domain.payment.repository.RefundRepository;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

@ExtendWith(MockitoExtension.class)
class RefundCommandServiceTest {

	private static final Long PAYMENT_ID = 100L;
	private static final Long ORDER_ID = 10L;

	@Mock
	PaymentRepository paymentRepository;
	@Mock
	RefundRepository refundRepository;
	@Mock
	OrderPaymentPort orderPaymentPort;
	@InjectMocks
	RefundCommandService refundCommandService;

	private Payment payment;

	@BeforeEach
	void setUp() {
		payment = Payment.create(ORDER_ID, 5000);
		ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
		ReflectionTestUtils.setField(payment, "status", PaymentStatus.REFUND_PENDING);
	}

	// 조건부 UPDATE(from → to)의 결과(바뀐 행 수)를 정한다
	private void givenStatusChange(PaymentStatus from, PaymentStatus to, int updatedRows) {
		given(paymentRepository.changeStatusIf(eq(PAYMENT_ID), eq(from), eq(to), any())).willReturn(updatedRows);
	}

	@Test
	@DisplayName("환불 시작: PAID면 REFUND_PENDING으로 바꾼다")
	void startRefund_success() {
		givenStatusChange(PaymentStatus.PAID, PaymentStatus.REFUND_PENDING, 1);

		refundCommandService.startRefund(PAYMENT_ID);

		verify(paymentRepository).changeStatusIf(eq(PAYMENT_ID), eq(PaymentStatus.PAID),
			eq(PaymentStatus.REFUND_PENDING), any());
	}

	@Test
	@DisplayName("환불 시작: PAID가 아니면(동시 요청에서 늦은 쪽 포함) INVALID_PAYMENT_STATUS")
	void startRefund_notPaid() {
		givenStatusChange(PaymentStatus.PAID, PaymentStatus.REFUND_PENDING, 0);

		assertThatThrownBy(() -> refundCommandService.startRefund(PAYMENT_ID))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);
	}

	@Test
	@DisplayName("환불 완료: REFUND_PENDING이면 REFUNDED로 바꾸고, 환불 이력을 저장하고, 주문 취소를 요청한다")
	void completeRefund_success() {
		givenStatusChange(PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED, 1);
		given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment));
		given(refundRepository.save(any(Refund.class))).willAnswer(inv -> inv.getArgument(0));

		Refund refund = refundCommandService.completeRefund(PAYMENT_ID, "단순 변심");

		assertThat(refund.getReason()).isEqualTo("단순 변심");
		assertThat(refund.getRefundedAt()).isNotNull();
		verify(orderPaymentPort).cancelByRefund(ORDER_ID);
	}

	@Test
	@DisplayName("환불 완료: REFUND_PENDING이 아니면 INVALID_PAYMENT_STATUS이고 이력 저장·주문 취소를 하지 않는다")
	void completeRefund_invalidStatus() {
		givenStatusChange(PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED, 0);

		assertThatThrownBy(() -> refundCommandService.completeRefund(PAYMENT_ID, "단순 변심"))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.INVALID_PAYMENT_STATUS);

		verify(refundRepository, never()).save(any());
		verify(orderPaymentPort, never()).cancelByRefund(any());
	}

	@Test
	@DisplayName("환불 완료: 결제가 없으면 PAYMENT_NOT_FOUND")
	void completeRefund_notFound() {
		givenStatusChange(PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED, 1);
		given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.empty());

		assertThatThrownBy(() -> refundCommandService.completeRefund(PAYMENT_ID, "단순 변심"))
			.isInstanceOf(CustomException.class)
			.extracting("errorCode").isEqualTo(ErrorCode.PAYMENT_NOT_FOUND);
	}

	@Test
	@DisplayName("환불 되돌림: REFUND_PENDING을 PAID로 되돌린다 (PG가 취소를 거절한 경우)")
	void revertRefund() {
		refundCommandService.revertRefund(PAYMENT_ID);

		verify(paymentRepository).changeStatusIf(eq(PAYMENT_ID), eq(PaymentStatus.REFUND_PENDING),
			eq(PaymentStatus.PAID), any());
	}
}
