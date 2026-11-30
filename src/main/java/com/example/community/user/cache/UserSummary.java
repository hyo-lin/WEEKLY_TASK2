package com.example.community.user.cache;

/** user:{id}:summary 에 저장되는 작성자 요약. 프로필 이미지가 없으면 profileImageUrl 은 null. */
public record UserSummary(String nickname, String profileImageUrl) {
}
