package com.dovideo.exception;

import com.dovideo.common.ErrorCode;
import com.dovideo.common.Result;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void shouldMapRateLimitedToHttp429() {
        BusinessException ex = new BusinessException(ErrorCode.RATE_LIMITED, "当前请求过多，请稍后再试");
        ResponseEntity<Result<Void>> response = handler.handleBusinessException(ex);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(429, response.getBody().getCode());
        assertEquals("当前请求过多，请稍后再试", response.getBody().getMessage());
    }

    @Test
    void shouldMapConflictToHttp409() {
        BusinessException ex = new BusinessException(ErrorCode.CONFLICT, "该文件正在合并中");
        ResponseEntity<Result<Void>> response = handler.handleBusinessException(ex);

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(409, response.getBody().getCode());
    }

    @Test
    void shouldMapServiceUnavailableToHttp503() {
        BusinessException ex = new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "系统繁忙，请重试");
        ResponseEntity<Result<Void>> response = handler.handleBusinessException(ex);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(503, response.getBody().getCode());
    }

    @Test
    void shouldOmitJsonBodyOnSseEventStreamRequestsToAvoidConverterError() {
        MockHttpServletRequest sseReq = new MockHttpServletRequest("GET", "/api/analysis/events/42");
        sseReq.addHeader("Accept", MediaType.TEXT_EVENT_STREAM_VALUE);
        BusinessException ex = new BusinessException(ErrorCode.UNAUTHORIZED, "未登录");

        ResponseEntity<Result<Void>> response = handler.handleBusinessException(ex, sseReq);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertNull(response.getBody());
    }

    @Test
    void shouldReturnNoContentForNormalSseTimeoutClose() {
        ResponseEntity<Void> response = handler.handleAsyncStreamClosed(new AsyncRequestTimeoutException());
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    }
}
