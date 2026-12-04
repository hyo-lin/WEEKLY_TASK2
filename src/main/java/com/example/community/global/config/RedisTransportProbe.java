package com.example.community.global.config;

import io.lettuce.core.resource.NettyCustomizer;
import io.netty.channel.Channel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollSocketChannel;

/**
 * Lettuce 가 만든 Redis 소켓에서 TCP_USER_TIMEOUT 값을 읽어 둔다 (#55). 설정값이 아니라 소켓에 실제로 걸린 값이다.
 * epoll 을 쓸 수 없으면 Lettuce 는 NIO 로 동작하고 TCP_USER_TIMEOUT 을 적용하지 않는다.
 */
public class RedisTransportProbe implements NettyCustomizer {

    private volatile String channelType;
    private volatile int tcpUserTimeoutMs;

    @Override
    public void afterChannelInitialized(Channel channel) {
        tcpUserTimeoutMs = channel instanceof EpollSocketChannel epoll ? epoll.config().getTcpUserTimeout() : 0;
        channelType = channel.getClass().getSimpleName();
    }

    /** 한 줄 요약. 예: epollAvailable=true tcpUserTimeout=APPLIED(5000ms) channel=EpollSocketChannel */
    public String describe() {
        boolean available = Epoll.isAvailable();
        String type = channelType;
        String userTimeout = type == null ? "UNKNOWN" : tcpUserTimeoutMs > 0 ? "APPLIED(" + tcpUserTimeoutMs + "ms)" : "NOT_APPLIED";
        return "epollAvailable=" + available + " tcpUserTimeout=" + userTimeout + " channel=" + (type == null ? "none" : type)
                + (available ? "" : " epollUnavailableCause=" + Epoll.unavailabilityCause());
    }
}
