-- 비교 후 저장(CAS). 독자가 DB 를 읽기 "전에" 받아 둔 토큰(ARGV[1])이 지금도 같을 때만 값을 저장한다.
-- 그 사이 작성자가 수정을 커밋하고 토큰을 바꿨다면(bump_version.lua) 옛 값을 읽은 독자의 저장은 거부된다.
-- 버전 키가 "없으면" 무조건 거부한다. 없는 키를 "0" 같은 값으로 보면 Redis 상태가 사라졌을 때
-- 이전 세대의 독자가 다시 통과한다. 독자는 읽을 때 read_or_init.lua 로 토큰을 만들어 두므로 정상 흐름에서는 키가 항상 있다.
-- 저장에 성공하면 버전 키의 TTL 을 version-ttl 로 연장한다. version-ttl > 본문 최대 TTL 이므로 버전 키가 항상 본문보다 오래 산다.
--
-- KEYS[1] 버전 키
-- KEYS[2] 값 키
-- ARGV[1] 독자가 읽어 둔 토큰
-- ARGV[2] 저장할 값(직렬화된 JSON)
-- ARGV[3] 본문 TTL(초)
-- ARGV[4] 버전 키 TTL(초)
-- 반환: 1 저장함, 0 키가 없거나 토큰이 달라 저장하지 않음
local current = redis.call('GET', KEYS[1])
if not current or current ~= ARGV[1] then
  return 0
end
redis.call('SET', KEYS[2], ARGV[2], 'EX', tonumber(ARGV[3]))
redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
return 1
