package com.example.community.post.service;

import com.example.community.global.exception.GeneralException;
import com.example.community.global.response.StatusCode;
import com.example.community.image.service.PostImageService;
import com.example.community.image.service.ProfileImageService;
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
import com.example.community.user.model.User;
import com.example.community.user.repository.UserRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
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

        List<PostResponse> posts = results.stream()
                .map(p -> PostResponse.from(
                        p.getPostId(),
                        p.getTitle(),
                        p.getUserId(),
                        p.getNickname(),
                        false,   // isLiked - 검색에서 좋아요 여부까지 필요하면 postLikeRepository로 배치 조회 추가 필요
                        p.getLikeCount(),
                        p.getViewCount() + viewCountBuffer.get(p.getPostId()),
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
        userRepository.findById(userId)
                .orElseThrow(() -> new GeneralException(StatusCode.USER_NOT_FOUND));
        Slice<Post> slice = postRepository.findAllActive(cursor, PageRequest.of(0, size));

        // 작성자 프로필 이미지는 한 번에 IN 조회 (글마다 단건 조회하던 N+1 제거, searchPosts 와 같은 패턴)
        List<Long> userIds = slice.getContent().stream()
                .map(post -> post.getUser().getId())
                .distinct()
                .collect(Collectors.toList());
        Map<Long, String> imageUrlMap = profileImageService.getImageUrlsByUserIds(userIds);

        List<PostResponse> posts = slice.getContent().stream()
                .map(post -> PostResponse.from(post,
                        post.getViewCount() + viewCountBuffer.get(post.getId()),
                        List.of(),
                        imageUrlMap.get(post.getUser().getId()), false))   // 이미지 없는 사용자는 null
                .collect(Collectors.toList());
        return new PostCursorResponse(posts, slice.hasNext());
    }


    // 게시글 상세조회, 이미지 URL 목록 포함
    @Transactional(readOnly = true)
    public PostResponse getPost(Long userId, Long postId) {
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
    }

    // 공통: 게시글 조회 + 없으면 예외
    private Post findPostOrThrow(Long postId) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .orElseThrow(() -> new GeneralException(StatusCode.POST_NOT_FOUND));
    }
}
