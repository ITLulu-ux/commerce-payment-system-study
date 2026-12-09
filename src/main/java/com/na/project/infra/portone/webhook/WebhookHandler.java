package com.na.project.infra.portone.webhook;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.na.project.domain.payment.service.PaymentFacade;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import io.portone.sdk.server.webhook.Webhook;
import io.portone.sdk.server.webhook.WebhookTransactionCancelledCancelled;
import io.portone.sdk.server.webhook.WebhookTransactionFailed;
import io.portone.sdk.server.webhook.WebhookTransactionPaid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
public class WebhookHandler {
	private final PaymentFacade paymentFacade;
	private final WebhookEventService webhookEventService;

	public void handle(String webhookId, Webhook webhook, String rawPayload) {
		String type = webhook.getClass().getSimpleName();
		Optional<WebhookEvent> saved = webhookEventService.saveIfNotDuplicate(webhookId, type, rawPayload);
		if (saved.isEmpty()) {
			log.info("[Webhook] id={} type={} → DUPLICATE (IGNORED)", webhookId, type);
			return;
		}
		Long eventId = saved.get().getId();
		try {
			if (webhook instanceof WebhookTransactionPaid p) {
				confirm(eventId, webhookId, type, p.getData().getPaymentId());
			} else if (webhook instanceof WebhookTransactionFailed f) {
				confirm(eventId, webhookId, type, f.getData().getPaymentId());
			} else if (webhook instanceof WebhookTransactionCancelledCancelled) {
				webhookEventService.markIgnored(eventId, "취소 웹훅은 기록만 (환불 API가 상태 변경)");
				log.info("[Webhook] id={} type={} → IGNORED (cancel)", webhookId, type);
			} else {
				webhookEventService.markIgnored(eventId, "처리 대상 아님: " + type);
				log.info("[Webhook] id={} type={} → IGNORED (unsupported)", webhookId, type);
			}
		} catch (Exception e) {
			log.error("[Webhook] id={} type={} eventId={} → FAILED", webhookId, type, eventId, e);
			webhookEventService.markFailed(eventId, e.getMessage());
		}

	}

	// Paid·Failed 공통: Confirm API와 같은 확정 로직 사용
	private void confirm(Long eventId, String webhookId, String type, String portonePaymentId) {
		try {
			paymentFacade.confirmPayment(portonePaymentId);
			webhookEventService.markProcessed(eventId);
			log.info("[Webhook] id={} type={} → PROCESSED", webhookId, type);
		} catch (CustomException e) {
			ErrorCode code = e.getErrorCode();
			if (code == ErrorCode.INVALID_PAYMENT_STATUS) {
				webhookEventService.markIgnored(eventId, "이미 처리된 결제");
				log.info("[Webhook] id={} type={} → IGNORED (already processed)", webhookId, type);
			} else if (code == ErrorCode.PAYMENT_NOT_PAID || code == ErrorCode.AMOUNT_MISMATCH
				|| code == ErrorCode.ORDER_ALREADY_CANCELLED) {
				// 확정 로직이 실패 처리(필요 시 PG 취소)까지 끝낸 상태
				webhookEventService.markProcessed(eventId);
				log.info("[Webhook] id={} type={} → PROCESSED ({})", webhookId, type, code);
			} else {
				throw e;   // 결제 없음, PG 통신 오류 등은 바깥 catch에서 FAILED
			}
		}
	}

}