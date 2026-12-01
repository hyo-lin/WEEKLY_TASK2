-- 새 세대 토큰으로 버전을 바꾸고 값을 지운다. 두 동작을 한 스크립트로 묶어 원자적으로 실행한다.
-- SET 과 DEL 사이에 독자의 CAS(cas_set.lua)가 끼어들 수 없다.
-- 버전은 단조 증가 정수가 아니라 매번 새로 만든 토큰(UUID)이다. Redis 상태가 사라져도 이전 세대의 토큰이 다시 나오지 않는다.
-- 토큰은 Java 에서 만들어 ARGV 로 넘긴다(Lua 안에서는 무작위 값을 만들지 않는다).
-- 버전 키는 TTL 이 없다(volatile-lru 축출 대상이 아님).
--
-- KEYS[1] 버전 키
-- KEYS[2] 값 키
-- ARGV[1] 새 세대 토큰
-- 반환: 1
redis.call('SET', KEYS[1], ARGV[1])
redis.call('DEL', KEYS[2])
return 1
