package com.example.community.fault;

import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network.Ipam;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.OutputFrame;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Redis 가 다른 주소의 새 컨테이너로 바뀌었을 때, 클라이언트가 몇 초 만에 새 Redis 에 닿는지 잰다 (#55).
 * TCP_USER_TIMEOUT 은 Linux 에서만 동작하므로 클라이언트({@link RedisProbe})를 운영 실행 이미지와 같은 Linux 컨테이너에서 돌린다.
 * <ul>
 * <li>SILENT: 옛 Redis 를 네트워크에서 떼어낸다. FIN/RST 가 오지 않는다 (노드 전원 중지와 비슷).</li>
 * <li>CLOSED: 옛 Redis 를 정상 중지한다. 연결은 바로 닫히고 재연결 백오프만 남는다.</li>
 * </ul>
 * 운영(ClusterIP + conntrack)과 달리 컨테이너 IP 로 직접 연결하므로 절대값이 아니라 설정 간 비교로 본다.
 */
@Tag("fault")
class RedisReconnectTest {

    static final Duration OUTAGE = Duration.ofSeconds(90);
    static final Duration OBSERVE = Duration.ofSeconds(60);
    static final List<String> MODES = List.of("legacy-default", "legacy-cache", "improved");

    enum Failure { SILENT, CLOSED }

    @Test
    void recoversAfterRedisVanishesSilently() throws Exception {
        measure(Failure.SILENT);
    }

    @Test
    void recoversAfterRedisIsStopped() throws Exception {
        measure(Failure.CLOSED);
    }

    private void measure(Failure failure) throws Exception {
        int net = ThreadLocalRandom.current().nextInt(1, 250);
        String subnet = "10.213." + net + ".";
        try (Network network = Network.builder()
                .createNetworkCmdModifier(cmd -> cmd.withIpam(new Ipam().withConfig(new Ipam.Config().withSubnet(subnet + "0/24"))))
                .build();
             GenericContainer<?> oldRedis = redis();
             GenericContainer<?> newRedis = redis()) {
            oldRedis.start();
            oldRedis.execInContainer("redis-cli", "set", "who", "old");
            attach(network, oldRedis, subnet + "10");

            Map<String, GenericContainer<?>> probes = new LinkedHashMap<>();
            Map<String, List<Line>> logs = new LinkedHashMap<>();
            try {
                for (String mode : MODES) {
                    List<Line> lines = new CopyOnWriteArrayList<>();
                    logs.put(mode, lines);
                    GenericContainer<?> probe = probe(mode, subnet + "10").withNetwork(network)
                            .withLogConsumer((OutputFrame f) -> lines.add(new Line(System.currentTimeMillis(), f.getUtf8String().strip())));
                    probes.put(mode, probe);
                    probe.start();
                }
                Thread.sleep(5_000);
                logs.forEach((mode, lines) -> assertThat(lines).as(mode + " 정상 상태").anyMatch(l -> l.text.equals("OK old")));
                assertThat(logs.get("improved")).anyMatch(l -> l.text.startsWith("transport epollAvailable=true tcpUserTimeout=APPLIED(5000ms)"));

                if (failure == Failure.SILENT) {
                    DockerClientFactory.instance().client().disconnectFromNetworkCmd()
                            .withNetworkId(network.getId()).withContainerId(oldRedis.getContainerId()).exec();
                } else {
                    DockerClientFactory.instance().client().stopContainerCmd(oldRedis.getContainerId()).exec();
                }
                Thread.sleep(OUTAGE.toMillis());

                newRedis.start();
                newRedis.execInContainer("redis-cli", "set", "who", "new");
                attach(network, newRedis, subnet + "11");
                for (GenericContainer<?> probe : probes.values()) {
                    probe.execInContainer("sh", "-c", "echo " + subnet + "11 > /tmp/redis-ip");
                }
                long readyAt = System.currentTimeMillis();
                Thread.sleep(OBSERVE.toMillis());

                Map<String, Long> recoveryMs = new LinkedHashMap<>();
                logs.forEach((mode, lines) -> recoveryMs.put(mode, lines.stream()
                        .filter(l -> l.text.equals("OK new")).mapToLong(l -> l.at - readyAt).findFirst().orElse(-1)));
                System.out.println("[FAULT] reconnect " + failure + " outage=" + OUTAGE.toSeconds() + "s recoveryMs=" + recoveryMs
                        + " (-1 = " + OBSERVE.toSeconds() + "s 안에 복귀 못 함)");
                assertThat(recoveryMs.get("improved")).isBetween(0L, 5_000L);
            } finally {
                probes.values().forEach(GenericContainer::stop);
                if (failure == Failure.SILENT) {
                    oldRedis.stop();
                }
            }
        }
    }

    record Line(long at, String text) {
    }

    private static GenericContainer<?> redis() {
        return new GenericContainer<>("redis:7").waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\s", 1));
    }

    private static void attach(Network network, GenericContainer<?> container, String ip) {
        DockerClientFactory.instance().client().connectToNetworkCmd()
                .withNetworkId(network.getId())
                .withContainerId(container.getContainerId())
                .withContainerNetwork(new ContainerNetwork()
                        .withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(ip)))
                .exec();
    }

    private static GenericContainer<?> probe(String mode, String oldIp) {
        String classpath = System.getProperty("probe.classpath");
        assertThat(classpath).as("./gradlew faultTest 로 실행해야 한다").isNotNull();
        GenericContainer<?> probe = new GenericContainer<>("eclipse-temurin:26-jre-alpine");
        List<String> entries = new ArrayList<>();
        for (String path : classpath.split(File.pathSeparator)) {
            if (!new File(path).exists()) continue;
            String target = "/cp/" + entries.size() + (path.endsWith(".jar") ? ".jar" : "");
            probe.withCopyFileToContainer(MountableFile.forHostPath(path), target);
            entries.add(target);
        }
        return probe.withCommand("java", "--enable-native-access=ALL-UNNAMED",
                        "-Dlogback.configurationFile=probe-logback.xml",
                        "-cp", String.join(":", entries), RedisProbe.class.getName(), mode, oldIp)
                .waitingFor(Wait.forLogMessage("OK old\\s*", 1).withStartupTimeout(Duration.ofMinutes(2)));
    }
}
