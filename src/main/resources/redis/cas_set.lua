-- 비교 후 저장(CAS). 독자가 DB 를 읽기 "전에" 읽어 둔 버전(ARGV[1])이 지금도 같을 때만 값을 저장한다.
-- 그 사이 작성자가 수정을 커밋하고 버전을 올렸다면(bump_version.lua) 옛 값을 읽은 독자의 저장은 거부된다.
--
-- KEYS[1] 버전 키   (없으면 "0" 으로 본다)
-- KEYS[2] 값 키
-- ARGV[1] 독자가 읽어 둔 버전
-- ARGV[2] 저장할 값(직렬화된 JSON)
-- ARGV[3] TTL(초)
-- 반환: 1 저장함, 0 버전이 달라 저장하지 않음
local current = redis.call('GET', KEYS[1])
if not current then
  current = '0'
end
if current ~= ARGV[1] then
  return 0
end
redis.call('SET', KEYS[2], ARGV[2], 'EX', tonumber(ARGV[3]))
return 1
