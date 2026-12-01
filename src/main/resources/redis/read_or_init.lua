-- 독자 읽기: 토큰과 값을 한 번에 읽는다(Redis 왕복 1회). 버전 키가 없으면 ARGV[1] 의 새 토큰으로(EX version-ttl) 만든다.
-- 동시에 키 없는 독자 둘이 와도 스크립트가 원자적이라 먼저 실행된 쪽의 토큰을 둘 다 받는다.
-- 버전 키가 없었다면 값 키가 남아 있어도 믿지 않고 miss 로 돌려주고, 그 값은 같은 스크립트에서 지운다(어느 세대의 값인지 알 수 없다).
-- 토큰은 Java 에서 만들어 ARGV 로 넘긴다.
--
-- KEYS[1] 버전 키
-- KEYS[2] 값 키
-- ARGV[1] 키가 없을 때 쓸 새 토큰
-- ARGV[2] 버전 키 TTL(초)
-- 반환: { 토큰, 값 또는 nil }
local ver = redis.call('GET', KEYS[1])
if not ver then
  redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
  redis.call('DEL', KEYS[2])
  return { ARGV[1], false }
end
return { ver, redis.call('GET', KEYS[2]) or false }
