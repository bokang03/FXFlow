package com.fxflow.global.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("RestClientConfig - 외부 API 호출 공통 타임아웃")
class RestClientConfigTest {

    @Test
    @DisplayName("상대 서버가 연결만 받고 응답하지 않으면 무기한 대기하지 않고 실패한다")
    void unresponsiveServer_failsWithinTimeout() throws Exception {
        // given - 연결은 수락되지만(backlog) 아무 응답도 보내지 않는 서버
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            RestClient restClient = new RestClientConfig().restClientBuilder().build();
            String url = "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort();

            // when & then - 읽기 타임아웃(5초)에 여유를 둔 10초 안에 끝나야 한다
            assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                    assertThatThrownBy(() -> restClient.get().uri(url).retrieve().toBodilessEntity())
                            .isInstanceOf(ResourceAccessException.class));
        }
    }

    @Test
    @DisplayName("빌더는 주입받을 때마다 새로 만들어져 서로의 설정에 영향을 주지 않는다")
    void builderIsPrototype() {
        try (var context = new AnnotationConfigApplicationContext(RestClientConfig.class)) {
            assertThat(context.getBean(RestClient.Builder.class))
                    .isNotSameAs(context.getBean(RestClient.Builder.class));
        }
    }
}
