package com.na.project.domain.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.port.OrderPaymentInfo;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.port.PaymentGateway;
import com.na.project.domain.payment.port.PaymentGatewayResponse;
import com.na.project.domain.payment.repository.PaymentRepository;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

/**
 * 결제 확정 동시성 테스트.
 * Confirm API와 웹훅이 동시에 들어오는 상황을 여러 스레드로 재현한다.
 *
 * - DB(H2)는 진짜: 조건부 UPDATE(WHERE status = 'IN_PROGRESS')가 실제로 한 번만 성공하는지 확인
 * - PortOne, 주문은 가짜(@MockitoBean): 외부 의존 없이 결제 쪽 로직만 검증
 * - 클래스에 @Transactional을 붙이지 않음: 스레드마다 각자 트랜잭션이 커밋돼야 실제 경쟁이 일어남
 */
@ActiveProfiles("test")
@SpringBootTest
class PaymentConfirmConcurrencyTest {

    private static final int THREAD_COUNT = 10; // Confirm + 웹훅(2개)보다 많이 몰아서 확실하게 검증
    private static final Long ORDER_ID = 1L;
    private static final int AMOUNT = 1000;

    @Autowired
    private PaymentFacade paymentFacade;

    @Autowired
    private PaymentRepository paymentRepository;

    @MockitoBean
    private PaymentGateway paymentGateway;

    @MockitoBean
    private OrderPaymentPort orderPaymentPort; // TemporaryOrderPaymentAdapter 대신 들어감

    @AfterEach
    void tearDown() {
        paymentRepository.deleteAll();
    }

    @Test
    @DisplayName("같은 결제에 확정 요청이 동시에 10개 와도 확정은 1번만 되고, 나머지는 INVALID_PAYMENT_STATUS")
    void confirmPayment_concurrent_onlyOnce() throws InterruptedException {
        // given: 결제 대기(IN_PROGRESS) 상태의 결제 1건
        Payment payment = paymentRepository.save(Payment.create(ORDER_ID, AMOUNT));
        String portonePaymentId = payment.getPortonePaymentId();

        given(paymentGateway.getPayment(portonePaymentId))
                .willReturn(new PaymentGatewayResponse(portonePaymentId, "PAID", AMOUNT));
        // 확정 직전 주문 상태 재확인: 결제 대기 중인 주문
        given(orderPaymentPort.getPaymentInfo(ORDER_ID))
                .willReturn(new OrderPaymentInfo(ORDER_ID, 1L, AMOUNT, "PENDING_PAYMENT"));

        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger conflictCount = new AtomicInteger();
        List<Throwable> unexpected = new CopyOnWriteArrayList<>();

        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        CountDownLatch ready = new CountDownLatch(THREAD_COUNT); // 모든 스레드 준비 완료 신호
        CountDownLatch start = new CountDownLatch(1);            // 출발 신호 (한 번에 출발)
        CountDownLatch done = new CountDownLatch(THREAD_COUNT);  // 모든 스레드 종료 신호

        // when
        for (int i = 0; i < THREAD_COUNT; i++) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    paymentFacade.confirmPayment(portonePaymentId);
                    successCount.incrementAndGet();
                } catch (CustomException e) {
                    if (e.getErrorCode() == ErrorCode.INVALID_PAYMENT_STATUS) {
                        conflictCount.incrementAndGet();
                    } else {
                        unexpected.add(e);
                    }
                } catch (Throwable e) {
                    unexpected.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown(); // 동시에 출발
        boolean finished = done.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        // then
        assertThat(finished).as("10초 안에 모든 요청이 끝나야 함").isTrue();
        assertThat(unexpected).as("예상하지 못한 예외").isEmpty();
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(conflictCount.get()).isEqualTo(THREAD_COUNT - 1);

        Payment result = paymentRepository.findById(payment.getId()).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(result.getPaidAt()).isNotNull();

        // 주문 결제 완료 처리도 1번만, 보상 취소는 한 번도 없어야 함
        verify(orderPaymentPort, times(1)).markPaid(ORDER_ID);
        verify(paymentGateway, never()).cancelPayment(anyString(), anyString(), anyString());
    }
}