package com.example.community;

import io.netty.channel.epoll.Epoll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.example.community.global.config.RedisTransportLogger;

import static org.assertj.core.api.Assertions.assertThat;

/** Redis 전송 방식 시작 로그 (#55). Linux(CI)에서는 APPLIED, epoll 이 없는 OS 에서는 NOT_APPLIED 여야 한다. */
@ExtendWith(OutputCaptureExtension.class)
class RedisTransportLogTest extends IntegrationTestBase {

    @Autowired RedisTransportLogger logger;

    @Test
    void logsEpollAvailabilityAndTcpUserTimeoutOnOneLine(CapturedOutput output) {
        logger.run(new DefaultApplicationArguments());   // 컨텍스트가 캐시돼 시작 시점의 출력은 잡히지 않을 수 있어 다시 실행한다

        String expected = Epoll.isAvailable()
                ? "epollAvailable=true tcpUserTimeout=APPLIED(5000ms) channel=EpollSocketChannel redis=reachable"
                : "epollAvailable=false tcpUserTimeout=NOT_APPLIED channel=NioSocketChannel";
        assertThat(output.getOut().lines().filter(l -> l.contains("Redis transport: ")))
                .singleElement().asString().contains("INFO").contains(expected);
    }
}
