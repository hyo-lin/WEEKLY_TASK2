package com.example.community.post.repository;

import com.example.community.post.dto.projection.PostBodyRow;
import com.example.community.post.dto.projection.PostCounters;
import com.example.community.post.dto.projection.PostSearchProjection;
import com.example.community.post.model.Post;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PostRepository extends JpaRepository<Post, Long> {

    @Query("SELECT p FROM Post p LEFT JOIN FETCH p.user LEFT JOIN FETCH p.stats WHERE p.deletedAt IS NULL AND (:cursor IS NULL OR p.id < :cursor) ORDER BY p.id DESC")
    Slice<Post> findAllActive(@Param("cursor") Long cursor, Pageable pageable);

    // 캐시 경로용 목록 쿼리. 작성자는 user:{id}:summary 캐시에서 읽으므로 user 를 fetch 하지 않는다(작성자는 id 만 쓰는 프록시).
    // user 조인이 없어 post PK 역방향 스캔 + LIMIT 조기 종료 계획이 그대로 유지된다.
    @Query("SELECT p FROM Post p LEFT JOIN FETCH p.stats WHERE p.deletedAt IS NULL AND (:cursor IS NULL OR p.id < :cursor) ORDER BY p.id DESC")
    Slice<Post> findAllActiveWithoutUser(@Param("cursor") Long cursor, Pageable pageable);

    // 상세 조회의 카운터 + 삭제 여부 확인. 삭제된 글이면 결과가 없다(= 캐시에 본문이 남아 있어도 404).
    @Query("SELECT p.viewCount AS viewCount, COALESCE(s.likeCount, 0) AS likeCount, COALESCE(s.commentCount, 0) AS commentCount " +
            "FROM Post p LEFT JOIN PostStats s ON s.postId = p.id WHERE p.id = :id AND p.deletedAt IS NULL")
    Optional<PostCounters> findDetailCounters(@Param("id") Long id);

    // 본문 캐시를 채울 때 쓰는 단건 조회. 엔티티(Post)로 읽으면 필수가 아닌 OneToOne(stats)이 즉시 로딩되어
    // post_stats select 가 한 번 더 나가므로, 필요한 컬럼만 projection 으로 읽는다. (p.user.id 는 조인 없이 FK 컬럼을 읽는다)
    @Query("SELECT p.id AS postId, p.title AS title, p.content AS content, p.user.id AS userId, p.createdAt AS createdAt " +
            "FROM Post p WHERE p.id = :id AND p.deletedAt IS NULL")
    Optional<PostBodyRow> findBodyById(@Param("id") Long id);

    // FULLTEXT 검색 (native query + Projection)
    @Query(value = "SELECT p.post_id as postId, u.user_id as userId, u.nickname as nickname, " +
            "p.title as title, p.view_count as viewCount, COALESCE(s.like_count, 0) as likeCount, " +
            "COALESCE(s.comment_count, 0) as commentCount, p.created_at as createdAt " +
            "FROM post p " +
            "JOIN user u ON p.user_id = u.user_id " +
            "LEFT JOIN post_stats s ON s.post_id = p.post_id " +
            "WHERE p.deleted_at IS NULL " +
            "AND (:cursor IS NULL OR p.post_id < :cursor) " +
            "AND MATCH(p.title) AGAINST(:keyword IN BOOLEAN MODE) " +
            "ORDER BY p.post_id DESC " +
            "LIMIT :size",
            nativeQuery = true)
    List<PostSearchProjection> searchByFulltext(@Param("keyword") String keyword,
                                                @Param("cursor") Long cursor,
                                                @Param("size") int size);

    // 카운터(post_stats)를 함께 읽는다. LEFT JOIN 이라 카운터 행이 없는 게시글도 사라지지 않고 카운터 0 으로 보인다.
    @Query("SELECT p FROM Post p LEFT JOIN FETCH p.stats WHERE p.id = :id AND p.deletedAt IS NULL")
    Optional<Post> findByIdAndDeletedAtIsNull(@Param("id") Long id);

    boolean existsByIdAndDeletedAtIsNull(Long id);
}
