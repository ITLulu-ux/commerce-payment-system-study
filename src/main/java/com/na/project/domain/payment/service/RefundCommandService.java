package com.na.project.domain.payment.service;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.entity.Refund;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.repository.PaymentRepository;
import com.na.project.domain.payment.repository.RefundRepository;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import lombok.RequiredArgsConstructor;

/**
 * 환불의 DB 변경만 담당한다. PG 호출은 RefundFacade가 트랜잭션 밖에서 한다.
 * 순서: startRefund(PAID → REFUND_PENDING) → PG 취소 → completeRefund 또는 revertRefund
 */
@Service
@RequiredArgsConstructor
public class RefundCommandService {

	private final PaymentRepository paymentRepository;
	private final RefundRepository refundRepository;
	private final OrderPaymentPort orderPaymentPort;

	// 1단계: PG 취소 전에 취소대기를 먼저 커밋한다 (우리 DB 먼저)
	@Transactional
	public void startRefund(Long paymentId) {
		int updated = paymentRepository.changeStatusIf(
			paymentId, PaymentStatus.PAID, PaymentStatus.REFUND_PENDING, LocalDateTime.now());

		if (updated == 0) {
			// PAID가 아님 (이미 환불 진행 중이거나 환불 완료, 결제 미완료)
			throw new CustomException(ErrorCode.INVALID_PAYMENT_STATUS);
		}
	}

	// 2단계(성공): PG 취소가 확인된 뒤에만 호출
	@Transactional
	public Refund completeRefund(Long paymentId, String reason) {
		// 1. 결제 상태 REFUND_PENDING → REFUNDED (동시에 두 요청이 와도 한 번만 성공)
		int updated = paymentRepository.changeStatusIf(
			paymentId, PaymentStatus.REFUND_PENDING, PaymentStatus.REFUNDED, LocalDateTime.now());
		if (updated == 0) {
			throw new CustomException(ErrorCode.INVALID_PAYMENT_STATUS);
		}

		Payment payment = paymentRepository.findById(paymentId)
			.orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));

		// 2. 환불 이력 저장 (payment_id unique라 중복 환불은 DB에서도 막힘)
		Refund refund = refundRepository.save(Refund.create(payment, reason));

		// 3. 주문 취소 + 재고 복구 (같은 트랜잭션이라 실패하면 1, 2번도 롤백 → REFUND_PENDING으로 남음)
		orderPaymentPort.cancelByRefund(payment.getOrderId());

		return refund;
	}

	// 2단계(거절): PG가 취소를 확실히 거절했을 때만 호출. 보상으로 PAID로 되돌린다
	@Transactional
	public void revertRefund(Long paymentId) {
		paymentRepository.changeStatusIf(
			paymentId, PaymentStatus.REFUND_PENDING, PaymentStatus.PAID, LocalDateTime.now());
	}
}
