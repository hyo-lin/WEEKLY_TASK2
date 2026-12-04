package com.example.community.post.service;

import com.example.community.global.exception.GeneralException;
import com.example.community.global.response.StatusCode;
import com.example.community.global.cache.CacheInvalidator;
import com.example.community.global.cache.CacheKeys;
import com.example.community.global.cache.CacheProperties;
import com.example.community.global.cache.RedisCache;
import com.example.community.image.service.PostImageService;
import com.example.community.image.service.ProfileImageService;
import com.example.community.post.cache.PostBody;
import com.example.community.post.dto.projection.PostBodyRow;
import com.example.community.post.dto.projection.PostCounters;
import com.example.community.post.dto.projection.PostSearchProjection;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.dto.response.PostCursorResponse;
import com.example.community.post.dto.response.PostResponse;
import com.example.community.post.model.Post;
import com.example.community.post.repository.PostRepository;
import com.example.community.post.repository.PostStatsRepository;
import com.example.community.postlike.repository.PostLikeRepository;
import com.example.community.postview.buffer.ViewCountBuffer;
import com.example.community.postview.event.PostViewedEvent;
import com.example.community.user.cache.UserSummary;
import com.example.community.user.model.User;
import com.example.community.user.repository.UserRepository;
import com.example.community.user.service.UserSummaryService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PostService {

    private final PostRepository postRepository;
    private final PostStatsRepository postStatsRepository;
    private final UserRepository userRepository;
    private final PostImageService postImageService;
    private final ApplicationEventPublisher eventPublisher;
    private final ViewCountBuffer viewCountBuffer;
    private final ProfileImageService profileImageService;
    private final PostLikeRepository postLikeRepository;
    private final CacheProperties cacheProperties;
    private final RedisCache<PostBody> postBodyCache;
    private final UserSummaryService userSummaryService;
    private final CacheInvalidator cacheInvalidator;

    // 게시글 검색
    @Transactional(readOnly = true)
    public PostCursorResponse searchPosts(Long userId, String keyword, Long cursor, int size) {
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));

        List<PostSearchProjection> fetched = postRepository.searchByFulltext(keyword, cursor, size + 1);
        boolean hasNext = fetched.size() > size;
        List<PostSearchProjection> results = hasNext ? fetched.subList(0, size) : fetched;

        // userId만 뽑아서 배치 조회 (N+1 방지, 프로필 이미지 때와 동일 패턴)
        List<Long> userIds = results.stream()
                .map(PostSearchProjection::getUserId)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, String> imageUrlMap = profileImageService.getImageUrlsByUserIds(userIds);
        Map<Long, Integer> buffered = viewCountBuffer.getAll(results.stream().map(PostSearchProjection::getPostId).toList());

        List<PostResponse> posts = results.stream()
                .map(p -> PostResponse.from(
                        p.getPostId(),
                        p.getTitle(),
                        p.getUserId(),
                        p.getNickname(),
                        false,   // isLiked - 검색에서 좋아요 여부까지 필요하면 postLikeRepository로 배치 조회 추가 필요
                        p.getLikeCount(),
                        p.getViewCount() + buffered.getOrDefault(p.getPostId(), 0),
                        p.getCommentCount(),
                        imageUrlMap.get(p.getUserId()),
                        p.getCreatedAt()))
                .collect(Collectors.toList());

        return new PostCursorResponse(posts, hasNext);
    }

    // 게시글 추가
    // 제목 26자 초과 시 invalid_title_length 반환
    // 필수값 누락 시 missing_required_fields 반환
    @Transactional
    public PostResponse createPost(Long userId, PostCreateRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        Post post = postRepository.save(request.toEntity(user));
        postStatsRepository.create(post.getId());   // 카운터 행 (0, 0)

        if (request.getAttachFileUrl() != null) {
            postImageService.assignPost(post, request.getAttachFileUrl());
        }

        List<String> imageUrls = postImageService.getImageUrls(post.getId());
        return PostResponse.from(post, 0, imageUrls,
                profileImageService.getImageUrl(userId),false);
    }

    // 목록에서는 이미지 미포함
    @Transactional(readOnly = true)
    public PostCursorResponse getPosts(Long userId, Long cursor, int size) {
        return cacheProperties.enabled() ? getPostsCached(userId, cursor, size) : getPostsFromDb(userId, cursor, size);
    }

    // 캐시 경로: 어떤 글이 들어가는지는 DB 쿼리로 정하고, 작성자 닉네임·프로필 이미지는 user:{id}:summary 를 MGET 으로 읽는다
    private PostCursorResponse getPostsCached(Long userId, Long cursor, int size) {
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        Slice<Post> slice = postRepository.findAllActiveWithoutUser(cursor, PageRequest.of(0, size));
        Map<Long, UserSummary> authors = userSummaryService.getAll(
                slice.getContent().stream().map(post -> post.getUser().getId()).toList());
        Map<Long, Integer> buffered = viewCountBuffer.getAll(slice.getContent().stream().map(Post::getId).toList());
        List<PostResponse> posts = slice.getContent().stream()
                .map(post -> PostResponse.from(post, authors.get(post.getUser().getId()),
                        post.getViewCount() + buffered.getOrDefault(post.getId(), 0)))
                .collect(Collectors.toList());
        return new PostCursorResponse(posts, slice.hasNext());
    }

    // 캐시를 끈 경우의 기존 경로 (#51)
    private PostCursorResponse getPostsFromDb(Long userId, Long cursor, int size) {
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        Slice<Post> slice = postRepository.findAllActive(cursor, PageRequest.of(0, size));

        // 작성자 프로필 이미지는 한 번에 IN 조회 (글마다 단건 조회하던 N+1 제거, searchPosts 와 같은 패턴)
        List<Long> userIds = slice.getContent().stream()
                .map(post -> post.getUser().getId())
                .distinct()
                .collect(Collectors.toList());
        Map<Long, String> imageUrlMap = profileImageService.getImageUrlsByUserIds(userIds);
        Map<Long, Integer> buffered = viewCountBuffer.getAll(slice.getContent().stream().map(Post::getId).toList());

        List<PostResponse> posts = slice.getContent().stream()
                .map(post -> PostResponse.from(post,
                        post.getViewCount() + buffered.getOrDefault(post.getId(), 0),
                        List.of(),
                        imageUrlMap.get(post.getUser().getId()), false))   // 이미지 없는 사용자는 null
                .collect(Collectors.toList());
        return new PostCursorResponse(posts, slice.hasNext());
    }


    // 게시글 상세조회, 이미지 URL 목록 포함
    @Transactional(readOnly = true)
    public PostResponse getPost(Long userId, Long postId) {
        return cacheProperties.enabled() ? getPostCached(userId, postId) : getPostFromDb(userId, postId);
    }

    /*
     * 캐시 경로. 본문(post:{id}:body)과 작성자 요약(user:{id}:summary)만 캐시에서 읽고, 나머지는 매번 DB·Redis 버퍼에서 합친다.
     *
     * 삭제된 글 처리: 카운터 쿼리(findDetailCounters)가 "deleted_at IS NULL" 조건을 포함하고, 이 쿼리는 캐시 hit 여부와 상관없이
     * 항상 실행된다. 삭제된 글이면 결과가 없어 POST_NOT_FOUND 가 되고, 캐시에 본문이 남아 있어도(삭제 후 캐시 삭제 실패 등)
     * 응답으로 나가지 않는다. 삭제 시 캐시 삭제는 커밋 후에 하는 정리일 뿐 정확성의 근거가 아니다.
     *
     * 채움 경쟁 방지(버전 CAS):
     *  ① 버전(post:{id}:ver)과 본문 캐시를 "DB 를 읽기 전에" 한 번에(Lua 1회) 읽는다. 버전 키가 없으면 이때 새 토큰을 만들어 둔다.
     *  ② miss 면 DB 에서 본문을 읽는다.
     *  ③ ①에서 받은 토큰이 지금도 있고 같을 때만 캐시에 저장한다(Lua CAS). 작성자는 수정 커밋 후 버전을 새 토큰으로 바꾸므로,
     *     ①~③ 사이에 수정이 커밋·무효화됐다면 옛 본문을 읽은 이 요청의 저장은 거부된다.
     *  ①이 ②보다 먼저여야 하는 이유: 반대(DB 읽고 버전 읽기)면, DB 를 읽은 뒤 작성자가 수정을 커밋하고 버전을 올린 다음에 버전을
     *  읽게 되어 "옛 본문 + 새 버전"이 짝지어져 CAS 를 통과해 버린다. 버전을 먼저 읽으면 그 옛 본문에는 반드시 옛 버전이 붙는다.
     *  이 메서드는 읽기 트랜잭션이고 MySQL 기본 격리 수준(REPEATABLE READ)은 트랜잭션의 "첫 SELECT" 시점에 스냅샷을 잡으므로,
     *  ①은 트랜잭션의 첫 DB 문장(요청자 조회)보다도 먼저 실행한다.
     *  Redis 오류면 ①이 빈 값을 돌려주어 캐시를 건너뛰고 DB 결과만 응답한다.
     *  글이 없거나 삭제되어 404 가 되는 경우에는 ①이 만든 토큰을 compare-and-delete 로 치운다(버전 키가 없는 ID 로 쌓이지 않게).
     */
    private PostResponse getPostCached(Long userId, Long postId) {
        String versionKey = CacheKeys.postVersion(postId);
        Optional<RedisCache.Versioned<PostBody>> cached = postBodyCache.getWithVersion(versionKey, CacheKeys.postBody(postId));   // ① (DB 보다 먼저)
        String token = cached.map(RedisCache.Versioned::version).orElse(null);
        try {
            return buildCachedResponse(userId, postId, cached, token);
        } catch (GeneralException e) {
            // 없는/삭제된 글: ① 이 만든 토큰이 남지 않게 치운다(없는 ID 로 키가 쌓이는 것을 막음). 토큰이 그대로일 때만 지우는 compare-and-delete 라
            // 그 사이 다른 요청이 바꾼 토큰은 건드리지 않고, Redis 오류는 무시되어 원래 응답(404)이 그대로 나간다.
            if (e.getStatusCode() == StatusCode.POST_NOT_FOUND) {
                postBodyCache.deleteVersionIfSame(versionKey, token);
            }
            throw e;
        }
    }

    private PostResponse buildCachedResponse(Long userId, Long postId, Optional<RedisCache.Versioned<PostBody>> cached, String token) {
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        PostCounters counters = postRepository.findDetailCounters(postId)
                .orElseThrow(() -> new GeneralException(StatusCode.POST_NOT_FOUND));

        PostBody body = cached.map(RedisCache.Versioned::value).orElse(null);
        if (body == null) {
            body = loadAndCacheBody(postId, token);   // ② ③
        }
        UserSummary author = userSummaryService.get(body.userId());

        int viewCount = counters.getViewCount() + viewCountBuffer.get(postId);
        eventPublisher.publishEvent(new PostViewedEvent(postId));   // 캐시 hit 여도 조회수는 올라간다

        boolean isLiked = postLikeRepository.existsByPostIdAndUserId(postId, userId);
        return PostResponse.from(body, author, isLiked, counters.getLikeCount(), viewCount, counters.getCommentCount());
    }

    /** @param versionBeforeRead ①에서 DB 읽기 전에 읽어 둔 버전. null 이면 Redis 오류였으므로 저장하지 않는다. */
    private PostBody loadAndCacheBody(Long postId, String versionBeforeRead) {
        PostBodyRow row = postRepository.findBodyById(postId)                                    // ②
                .orElseThrow(() -> new GeneralException(StatusCode.POST_NOT_FOUND));
        PostBody body = new PostBody(row.getPostId(), row.getTitle(), row.getContent(), row.getUserId(),
                row.getCreatedAt(), postImageService.getImageUrls(postId));
        if (versionBeforeRead != null) {
            postBodyCache.putIfVersion(CacheKeys.postVersion(postId), CacheKeys.postBody(postId), versionBeforeRead, body);   // ③
        }
        return body;
    }

    // 캐시를 끈 경우의 기존 경로
    private PostResponse getPostFromDb(Long userId, Long postId) {
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        Post post = findPostOrThrow(postId);
        int viewCount = post.getViewCount() + viewCountBuffer.get(postId);

        eventPublisher.publishEvent(new PostViewedEvent(postId));

        List<String> imageUrls = postImageService.getImageUrls(postId);
        boolean isLiked = postLikeRepository.existsByPostIdAndUserId(postId, userId);
        return PostResponse.from(post, viewCount, imageUrls,
                profileImageService.getImageUrl(post.getUser().getId()),isLiked);
    }

    // 게시글 수정
    @Transactional
    public PostResponse updatePost(Long postId, Long userId, PostUpdateRequest request) {
        Post post = findPostOrThrow(postId);
        if (!post.getUser().getId().equals(userId))
            throw new GeneralException(StatusCode.FORBIDDEN);

        post.update(request.getTitle(), request.getContent());
        if (request.getAttachFileUrl() != null) {
            postImageService.replaceImage(post, request.getAttachFileUrl());
        }

        cacheInvalidator.evictPostBody(postId);   // 커밋 이후에 삭제

        List<String> imageUrls = postImageService.getImageUrls(postId);
        return PostResponse.from(post, post.getViewCount(), imageUrls,
                profileImageService.getImageUrl(post.getUser().getId()),false);
    }

    // 게시글 삭제
    @Transactional
    public void deletePost(Long postId, Long userId) {
        Post post = findPostOrThrow(postId);
        if (!post.getUser().getId().equals(userId)) {
            throw new GeneralException(StatusCode.FORBIDDEN);
        }
        postImageService.softDeleteImages(postId);     // DB에 바로 반영됨
        postLikeRepository.deleteByPostId(postId);
        post.delete();
        cacheInvalidator.evictPostBody(postId);   // 커밋 이후에 삭제
    }

    // 공통: 게시글 조회 + 없으면 예외
    private Post findPostOrThrow(Long postId) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .orElseThrow(() -> new GeneralException(StatusCode.POST_NOT_FOUND));
    }
}
