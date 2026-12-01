package com.widyu.member;

import com.widyu.addressbookmark.AddressBookmark;
import com.widyu.fcm.MemberFcmToken;
import com.widyu.fcm.MemberNotificationSetting;
import com.widyu.global.entity.BaseTimeEntity;
import com.widyu.global.entity.Status;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Getter
@EqualsAndHashCode(callSuper = false, of = "id")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Member extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 20)
    private MemberRole role;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 20)
    private MemberType type;

    @Column(nullable = false)
    private String name;

    private String phoneNumber;

    private String profileImage;

    @OneToOne(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private LocalAccount localAccount;

    @OneToMany(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<SocialAccount> socialAccounts = new ArrayList<>();

    // 시니어일 경우: 본인의 프로필
    @OneToOne(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private SeniorProfile seniorProfile;

    @OneToMany(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<MemberFcmToken> memberFcmTokens = new ArrayList<>();

    @OneToMany(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<MemberNotificationSetting> notificationSettings = new ArrayList<>();

    @OneToMany(mappedBy = "member", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<AddressBookmark> addressBookmarks = new ArrayList<>();

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 20)
    private Status status;

    @Column(nullable = false)
    private long medicationAlarmRevision;

    @Column(nullable = false)
    private long notificationPolicyRevision;

    // 회원 본인이 탈퇴한 시각. 관리자 정지(withdraw)는 채우지 않아 INACTIVE 중 탈퇴만 가려낸다(LLD-0137).
    @Column(name = "withdrawn_at")
    private LocalDateTime withdrawnAt;

    // 탈퇴 30일 뒤 개인 자료를 지운 시각. 채워진 회원은 정리 작업이 다시 고르지 않는다(LLD-0187).
    @Column(name = "personal_data_purged_at")
    private LocalDateTime personalDataPurgedAt;

    @Builder(access = AccessLevel.PRIVATE)
    private Member(final MemberRole role, final MemberType type, final String name, final String phoneNumber,
                   final String profileImage, final Status status) {
        this.role = role;
        this.type = type;
        this.name = name;
        this.phoneNumber = phoneNumber;
        this.profileImage = profileImage;
        this.status = status;
    }

    public static Member createMember(final MemberType type, final String name, final String phoneNumber) {
        return Member.builder()
                .role(MemberRole.USER)
                .type(type)
                .name(name)
                .phoneNumber(phoneNumber)
                .status(Status.ACTIVE)
                .build();
    }

    public static Member createAdminMember(final String name, final String phoneNumber) {
        return Member.builder()
                .role(MemberRole.ADMIN)
                .type(MemberType.GUARDIAN)
                .name(name)
                .phoneNumber(phoneNumber)
                .status(Status.ACTIVE)
                .build();
    }

    public void markSocialAsNotFirst(String provider, String oauthId) {
        this.getSocialAccounts().stream()
                .filter(sa -> provider.equals(sa.getProvider()) && oauthId.equals(sa.getOauthId()))
                .findFirst()
                .ifPresent(SocialAccount::markNotFirst);
    }

    public SocialAccount getSocialAccount(String provider) {
        return this.getSocialAccounts().stream()
                .filter(sa -> provider.equals(sa.getProvider()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.UNSUPPORTED_OAUTH_PROVIDER));
    }

    public void updatePhoneNumber(String phoneNumber) {
        this.phoneNumber = phoneNumber;
    }

    public void updateName(String name) {
        this.name = name;
    }

    public void updateProfileImage(String profileImage) {
        this.profileImage = profileImage;
    }

    public void withdraw() {
        this.status = Status.INACTIVE;
    }

    public void markWithdrawn(LocalDateTime now) {
        withdraw();
        this.withdrawnAt = now;
    }

    public void reactivate() {
        this.status = Status.ACTIVE;
        this.withdrawnAt = null;
        // 다시 탈퇴하면 그 뒤 쌓인 자료도 30일 뒤 지워야 한다(LLD-0187).
        this.personalDataPurgedAt = null;
    }

    public long incrementMedicationAlarmRevision() {
        medicationAlarmRevision++;
        return medicationAlarmRevision;
    }

    public long incrementNotificationPolicyRevision() {
        notificationPolicyRevision++;
        return notificationPolicyRevision;
    }

    public void maskPersonalInfo() {
        this.name = "탈퇴회원";
        this.phoneNumber = null;
        this.profileImage = null;

        if (this.localAccount != null) {
            this.localAccount.maskEmail();
        }
        
        this.socialAccounts.forEach(SocialAccount::maskPersonalInfo);
    }
}
