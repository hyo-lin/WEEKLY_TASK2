-- compare-and-delete: 버전 키가 지금도 ARGV[1] 토큰일 때만 지운다.
-- 없는/삭제된 글의 상세 조회가 자기가 만든 토큰을 치울 때 쓴다. 그 사이 다른 요청이 토큰을 바꿨다면(수정·재생성 등) 지우지 않는다.
--
-- KEYS[1] 버전 키
-- ARGV[1] 이번 요청이 받은 토큰
-- 반환: 1 지움, 0 지우지 않음
if redis.call('GET', KEYS[1]) == ARGV[1] then
  redis.call('DEL', KEYS[1])
  return 1
end
return 0
