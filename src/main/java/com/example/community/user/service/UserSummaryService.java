package com.example.community.user.service;

import com.example.community.global.cache.CacheFillHook;
import com.example.community.global.cache.CacheKeys;
import com.example.community.global.cache.RedisCache;
import com.example.community.global.exception.GeneralException;
import com.example.community.global.response.StatusCode;
import com.example.community.image.service.ProfileImageService;
import com.example.community.user.cache.UserSummary;
import com.example.community.user.model.User;
import com.example.community.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 작성자 닉네임·프로필 이미지 조회. user:{id}:summary 를 MGET 으로 한 번에 읽고, 없는 것만 DB 에서 채운 뒤 캐시에 쓴다.
 * 캐시가 꺼져 있거나 Redis 가 죽어 있어도 같은 결과를 DB 로만 만들어 돌려준다.
 */
@Service
@RequiredArgsConstructor
public class UserSummaryService {

    private final UserRepository userRepository;
    private final ProfileImageService profileImageService;
    private final RedisCache<UserSummary> cache;
    private final CacheFillHook cacheFillHook;

    public UserSummary get(Long userId) {
        UserSummary summary = getAll(List.of(userId)).get(userId);
        if (summary == null) throw new GeneralException(StatusCode.USER_NOT_FOUND);
        return summary;
    }

    public Map<Long, UserSummary> getAll(Collection<Long> userIds) {
        Map<Long, UserSummary> result = new HashMap<>();
        List<Long> ids = userIds.stream().distinct().toList();
        if (ids.isEmpty()) return result;

        Map<String, UserSummary> cached = cache.multiGet(ids.stream().map(CacheKeys::userSummary).toList());
        List<Long> missing = new ArrayList<>();
        for (Long id : ids) {
            UserSummary s = cached.get(CacheKeys.userSummary(id));
            if (s != null) result.put(id, s); else missing.add(id);
        }
        if (missing.isEmpty()) return result;

        Map<Long, String> images = profileImageService.getImageUrlsByUserIds(missing);
        Map<String, UserSummary> toCache = new HashMap<>();
        for (User user : userRepository.findAllById(missing)) {
            UserSummary s = new UserSummary(user.getNickname(), images.get(user.getId()));
            result.put(user.getId(), s);
            toCache.put(CacheKeys.userSummary(user.getId()), s);
        }
        toCache.keySet().forEach(cacheFillHook::beforeStore);   // DB 조회 후 ~ 캐시 저장 전 (운영에서는 no-op)
        cache.putAll(toCache);   // 한 번의 왕복으로 채운다
        return result;
    }
}
