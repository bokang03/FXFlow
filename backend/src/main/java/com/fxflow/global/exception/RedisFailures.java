package com.fxflow.global.exception;

import io.lettuce.core.RedisException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;

/** DB 예외와 같은 계층(DataAccessException)을 쓰는 Redis 장애 예외를 구분한다. */
public final class RedisFailures {

    private RedisFailures() {
    }

    public static boolean isRedisFailure(Throwable e) {
        return e instanceof RedisConnectionFailureException
                || e instanceof RedisSystemException
                || (e instanceof QueryTimeoutException && e.getCause() instanceof RedisException);
    }
}
