package com.hmdp.utils;

import cn.hutool.core.bean.BeanUtil;
import com.hmdp.dto.UserDTO;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

import static com.hmdp.utils.RedisConstants.LOGIN_USER_KEY;
import static com.hmdp.utils.RedisConstants.LOGIN_USER_TTL;

public class RefreshTokenInterceptor implements AsyncHandlerInterceptor {
    private final StringRedisTemplate redis;

    public RefreshTokenInterceptor(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        UserHolder.removeUser();
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        String token = request.getHeader("Authorization");
        if (token == null || token.isBlank() || token.length() > 128) {
            return true;
        }
        String key = LOGIN_USER_KEY + token;
        Map<Object, Object> values = redis.opsForHash().entries(key);
        if (values.isEmpty()) {
            return true;
        }
        UserDTO user = BeanUtil.fillBeanWithMap(values, new UserDTO(), false);
        if (user.getId() != null && user.getId() > 0
                && Boolean.TRUE.equals(redis.expire(key, LOGIN_USER_TTL, TimeUnit.MINUTES))) {
            UserHolder.saveUser(user);
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserHolder.removeUser();
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        UserHolder.removeUser();
    }
}
