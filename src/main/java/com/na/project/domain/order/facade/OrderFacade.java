package com.na.project.domain.order.facade;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.na.project.domain.cart.entity.CartItem;
import com.na.project.domain.cart.service.CartItemService;
import com.na.project.domain.member.entity.Member;
import com.na.project.domain.member.service.MemberService;
import com.na.project.domain.order.dto.CheckoutResponse;
import com.na.project.domain.order.dto.OrderCheckoutRequest;
import com.na.project.domain.order.dto.OrderCheckoutResponse;
import com.na.project.domain.order.dto.OrderResponse;
import com.na.project.domain.order.entity.Order;
import com.na.project.domain.order.entity.OrderItem;
import com.na.project.domain.order.entity.OrderStatus;
import com.na.project.domain.order.service.OrderService;
import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.service.PaymentService;
import com.na.project.domain.product.entity.Product;
import com.na.project.domain.product.service.ProductService;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class OrderFacade {

	private static final int MAX_RETRIES = 3;
	private static final long BACKOFF_MILLIS = 30L;

	private final CartItemService cartItemService;
	private final MemberService memberService;
	private final OrderService orderService;
	private final PaymentService paymentService;
	private final ProductService productService;

	public CheckoutResponse getCheckout(Long memberId, List<Long> cartItemIds) {
		List<CartItem> cartItems = getValidateCartItems(
			memberId, cartItemIds != null ? cartItemIds : List.of()
		);

		List<CheckoutResponse.CheckoutItemResponse> items = cartItems.stream()
			.map(cartItem -> {
				int price = cartItem.getProduct().getPrice();
				int subtotal = price * cartItem.getQuantity();
				return new CheckoutResponse.CheckoutItemResponse(
					cartItem.getProductId(),
					cartItem.getProduct().getName(),
					price,
					cartItem.getQuantity(),
					subtotal
				);
			})
			.toList();

		int totalPrice = items.stream()
			.mapToInt(CheckoutResponse.CheckoutItemResponse::subtotal)
			.sum();

		return new CheckoutResponse(items, totalPrice);
	}

	@Transactional
	public OrderCheckoutResponse createOrder(Long memberId, OrderCheckoutRequest request) {
		List<Long> cartItemIds = (request != null) ? request.cartItemIds() : List.of();
		Member member = memberService.findById(memberId);
		List<CartItem> cartItems = getValidateCartItems(memberId, cartItemIds);

		for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
			try {
				OrderCheckoutResponse response = orderService.createOrderWithStockDeduction(
					member,
					cartItems,
					productService,
					paymentService,
					cartItemService
				);
				return response;
			} catch (ObjectOptimisticLockingFailureException e) {
				if (attempt == MAX_RETRIES) {
					throw new CustomException(ErrorCode.OPTIMISTIC_LOCK_FAILED);
				}
				sleepQuietly(BACKOFF_MILLIS * attempt);
			}
		}

		throw new CustomException(ErrorCode.OPTIMISTIC_LOCK_FAILED);
	}

	public List<OrderResponse> getOrders(Long memberId) {
		List<Order> orders = orderService.findOrderEntities(memberId);
		List<Long> orderIds = orders.stream().map(Order::getId).toList();
		Map<Long, String> paymentMap = paymentService.findPaymentIdMapByOrderIds(orderIds);

		return orders.stream()
			.map(order -> orderService.toResponse(order, paymentMap.get(order.getId())))
			.toList();
	}

	public OrderResponse getOrder(Long memberId, Long orderId) {
		Order order = orderService.findOrderEntity(orderId);
		if (!order.getMemberId().equals(memberId)) {
			throw new CustomException(ErrorCode.ORDER_NOT_FOUND);
		}
		String portonePaymentId = paymentService.findPaymentIdByOrderId(orderId).orElseThrow(
			() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND)
		);
		return orderService.toResponse(order, portonePaymentId);
	}

	private List<CartItem> getValidateCartItems(Long memberId, List<Long> cartItemIds) {
		List<CartItem> cartItems = cartItemIds.isEmpty()
			? cartItemService.findCartEntities(memberId)
			: cartItemService.findCartEntitiesByIds(memberId, cartItemIds);

		if (cartItems.isEmpty()) {
			throw new CustomException(ErrorCode.CART_EMPTY);
		}

		if (!cartItemIds.isEmpty() && cartItems.size() != cartItemIds.size()) {
			throw new CustomException(ErrorCode.CART_ITEM_NOT_FOUND);
		}

		return cartItems;
	}

	@Transactional
	public void cancelOrder(Long memberId, Long orderId) {
		Order order = orderService.findOrderEntity(orderId);
		if (!order.getMemberId().equals(memberId)) {
			throw new CustomException(ErrorCode.ORDER_NOT_FOUND);
		}
		// 결제 대기 중인 주문만 직접 취소할 수 있다.
		// 결제 완료(CONFIRMED) 주문은 PG 환불이 필요하므로 환불 API(/payments/{id}/cancel)로 처리한다
		if (order.getStatus() != OrderStatus.PENDING_PAYMENT) {
			throw new CustomException(ErrorCode.INVALID_ORDER_STATUS);
		}
		order.cancel();
		for (OrderItem orderItem : order.getOrderItems()) {
			Long productId = orderItem.getProduct().getId();
			int quantity = orderItem.getQuantity();
			productService.restoreStockOnce(productId, quantity);
		}
	}

	private void sleepQuietly(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			throw new CustomException(ErrorCode.OPTIMISTIC_LOCK_FAILED);
		}
	}
}