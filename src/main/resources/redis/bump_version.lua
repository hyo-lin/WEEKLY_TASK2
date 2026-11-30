-- 버전을 올리고 값을 지운다. 두 동작을 한 스크립트로 묶어 원자적으로 실행한다.
-- INCR 과 DEL 사이에 독자의 CAS(cas_set.lua)가 끼어들 수 없다.
-- 버전 키는 TTL 이 없다(volatile-lru 축출 대상이 아님).
--
-- KEYS[1] 버전 키
-- KEYS[2] 값 키
-- 반환: 올라간 버전
local version = redis.call('INCR', KEYS[1])
redis.call('DEL', KEYS[2])
return version
