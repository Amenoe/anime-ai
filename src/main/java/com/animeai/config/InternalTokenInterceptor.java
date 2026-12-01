package com.animeai.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 内部接口令牌校验（{@code X-Internal-Token}），由 {@link WebConfig} 统一拦截 {@code /internal/**}。
 *
 * <p>统一拦截确保新增内部端点默认受保护，避免个别 controller 漏写校验；
 * {@code ai.internal-token} 留空时关闭校验（仅限本地开发，生产必配）。
 */
@Component
public class InternalTokenInterceptor implements HandlerInterceptor {

    public static final String TOKEN_HEADER = "X-Internal-Token";

    private final AiProperties props;

    public InternalTokenInterceptor(AiProperties props) {
        this.props = props;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String expected = props.internalToken();
        if (!StringUtils.hasText(expected)) {
            return true;
        }
        String actual = request.getHeader(TOKEN_HEADER);
        if (!expected.equals(actual)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "内部令牌无效");
        }
        return true;
    }
}
