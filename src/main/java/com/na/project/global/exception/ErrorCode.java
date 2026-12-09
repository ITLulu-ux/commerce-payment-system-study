package com.na.project.global.exception;

import org.springframework.http.HttpStatus;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public enum ErrorCode {

	// 공통
	REQUEST_FORMAT_INVALID(HttpStatus.BAD_REQUEST, "G001", "요청 형식이 잘못되었습니다."),
	REQUEST_VALUE_INVALID(HttpStatus.BAD_REQUEST, "G002", "요청 값이 잘못되었습니다."),
	REQUEST_URL_INVALID(HttpStatus.NOT_FOUND, "G003", "URL 경로가 잘못되었습니다"),
	REQUEST_METHOD_INVALID(HttpStatus.METHOD_NOT_ALLOWED, "G004", "HTTP 메서드가 잘못되었습니다."),
	REQUEST_MEDIA_INVALID(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "G005", "지원하지 않는 미디어 타입입니다."),

	REQUEST_UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "G006", "인증되지 않은 사용자입니다."),
	REQUEST_FORBIDDEN(HttpStatus.FORBIDDEN, "G007", "권한이 없는 사용자입니다."),
	REQUEST_JWT_EXPIRED(HttpStatus.UNAUTHORIZED, "G008", "토큰이 만료되었습니다."),
	DB_INTEGRITY_VIOLATED(HttpStatus.CONFLICT, "G009", "중복되었거나 처리될 수 없는 데이터입니다."),
	OPTIMISTIC_LOCK_FAILED(HttpStatus.CONFLICT, "G010", "동시에 요청이 처리되어 반영되지 않았습니다. 다시 시도해주세요"),

	SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "G500", "서버 내부 오류입니다."),

	// 계정 (회원, 관리자)
	DUPLICATED_EMAIL(HttpStatus.CONFLICT, "AC001", "이미 사용중인 이메일입니다."),
	DUPLICATED_PHONE_NUMBER(HttpStatus.CONFLICT, "AC002", "이미 사용중인 전화번호입니다."),
	LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "AC003", "이메일 또는 비밀번호가 올바르지 않습니다."),
	PASSWORD_MISMATCH(HttpStatus.BAD_REQUEST, "AC004", "현재 비밀번호가 일치하지 않습니다."),   // ★ 추가

	// 회원
	MEMBER_NOT_FOUND(HttpStatus.NOT_FOUND, "M003", "회원을 찾을 수 없습니다."),
	// 관리자
	REQUEST_ADMIN_JWT_CHANGED(HttpStatus.UNAUTHORIZED, "A001", "관리자의 정보가 변경되었습니다. 다시 로그인 해주세요."),
	ADMIN_NOT_ACTIVE(HttpStatus.FORBIDDEN, "A002", "관리자가 활성 상태가 아닙니다."),
	ADMIN_NOT_FOUND(HttpStatus.NOT_FOUND, "A003", "관리자를 찾을 수 없습니다."),
	LAST_SUPER_ADMIN(HttpStatus.CONFLICT, "A004", "마지막 슈퍼 관리자이므로 탈퇴할 수 없습니다."),
	INVALID_SIGNUP_ROLE(HttpStatus.BAD_REQUEST, "A005", "슈퍼 관리자로 가입할 수 없습니다."),
	SUPER_CHANGE_REJECTED(HttpStatus.BAD_REQUEST, "A006", "슈퍼 관리자를 변경할 수 없습니다."),
	ADMIN_STATUS_CHANGE_REJECTED(HttpStatus.BAD_REQUEST, "A007", "변경할 수 없는 관리자 상태입니다."),

	// 상품
	INVALID_QUANTITY(HttpStatus.BAD_REQUEST, "P001", "유효하지 않은 수량입니다."),
	INSUFFICIENT_STOCK(HttpStatus.BAD_REQUEST, "P002", "재고가 부족합니다."),
	INVALID_PRODUCT_STATUS(HttpStatus.BAD_REQUEST, "P003", "판매 상태는 필수입니다."),
	PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "P004", "존재하지 않는 상품입니다."),

	//장바구니
	CART_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "C001", "장바구니 항목을 찾을 수 없습니다."),
	CART_ITEM_INVALID_QUANTITY(HttpStatus.BAD_REQUEST, "C002", "장바구니 수량은 1 이상이어야 합니다."),
	CART_EMPTY(HttpStatus.BAD_REQUEST,"C003", "장바구니가 비어있습니다."),

	// 주문
	ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "O001", "주문을 찾을 수 없습니다."),
	ORDER_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "O002", "주문 항목을 찾을 수 없습니다."),
	INVALID_ORDER_STATUS(HttpStatus.BAD_REQUEST, "O003", "현재 주문 상태에서는 상태를 변경할 수 없습니다."),

	// 결제
	// Payment
	PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "PY001", "존재하지 않는 결제입니다."),
	FORBIDDEN_PAYMENT(HttpStatus.FORBIDDEN, "PY002", "본인의 주문·결제가 아닙니다."),
	AMOUNT_MISMATCH(HttpStatus.BAD_REQUEST, "PY003", "결제 금액이 주문 금액과 일치하지 않습니다."),
	PAYMENT_NOT_PAID(HttpStatus.BAD_REQUEST, "PY004", "PG사 결제가 완료되지 않았습니다."),
	INVALID_PAYMENT_STATUS(HttpStatus.CONFLICT, "PY005", "현재 결제 상태에서 처리할 수 없는 요청입니다."),
	PG_COMMUNICATION_ERROR(HttpStatus.BAD_GATEWAY, "PY006", "결제사와의 통신에 실패했습니다."),
	ORDER_ALREADY_CANCELLED(HttpStatus.CONFLICT, "PY007", "이미 취소된 주문이라 결제를 자동 취소했습니다."),
	WEBHOOK_EVENT_NOT_FOUND(HttpStatus.NOT_FOUND, "W001", "웹훅 이벤트를 찾을 수 없습니다.")
	// ...

	;
	private final HttpStatus status;

	// 에러 식별 코드. 도메인 접두사 + 번호 (예: 상품 P001, 회원 M001)
	private final String code;

	private final String message;
}