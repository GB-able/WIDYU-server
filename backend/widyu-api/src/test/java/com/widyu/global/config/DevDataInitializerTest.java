package com.widyu.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.widyu.album.repository.AlbumRepository;
import com.widyu.goal.healthschedule.repository.HealthScheduleRepository;
import com.widyu.goal.medicineschedule.repository.MedicineRepository;
import com.widyu.goal.medicineschedule.repository.MedicineScheduleRepository;
import com.widyu.goal.walk.repository.WalkRepository;
import com.widyu.member.Family;
import com.widyu.member.LocalAccount;
import com.widyu.member.Member;
import com.widyu.medicine.Medicine;
import com.widyu.member.repository.FamilyMembershipRepository;
import com.widyu.member.repository.FamilyRepository;
import com.widyu.member.repository.LocalAccountRepository;
import com.widyu.member.repository.MemberRepository;
import com.widyu.member.repository.SeniorProfileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class DevDataInitializerTest {

    @Mock private MemberRepository memberRepository;
    @Mock private LocalAccountRepository localAccountRepository;
    @Mock private FamilyRepository familyRepository;
    @Mock private FamilyMembershipRepository familyMembershipRepository;
    @Mock private SeniorProfileRepository seniorProfileRepository;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private AlbumRepository albumRepository;
    @Mock private MedicineRepository medicineRepository;
    @Mock private MedicineScheduleRepository medicineScheduleRepository;
    @Mock private WalkRepository walkRepository;
    @Mock private HealthScheduleRepository healthScheduleRepository;

    @InjectMocks
    private DevDataInitializer initializer;

    private final Logger logger = (Logger) LoggerFactory.getLogger(DevDataInitializer.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void setUp() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("시드 비밀번호가 비어 있으면 경고만 남기고 시드 데이터를 만들지 않는다")
    void 시드_비밀번호가_비어_있으면_경고만_남기고_시드_데이터를_만들지_않는다() {
        // given
        ReflectionTestUtils.setField(initializer, "seedPassword", "");

        // when
        initializer.run();

        // then
        verifyNoInteractions(passwordEncoder, localAccountRepository, memberRepository, albumRepository);
        assertThat(appender.list).anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
    }

    @Test
    @DisplayName("시드 비밀번호가 있으면 그 값으로 암호화하고 값을 로그에 남기지 않는다")
    void 시드_비밀번호가_있으면_그_값으로_암호화하고_값을_로그에_남기지_않는다() {
        // given
        String configured = "configured-seed-value";
        ReflectionTestUtils.setField(initializer, "seedPassword", configured);
        given(localAccountRepository.existsByEmail("test_guardian_a1@widyu.dev")).willReturn(true);
        given(albumRepository.count()).willReturn(1L);

        // when
        initializer.run();

        // then
        verify(passwordEncoder).encode(configured);
        assertThat(appender.list).noneSatisfy(
                event -> assertThat(event.getFormattedMessage()).contains(configured));
    }

    @Test
    @DisplayName("시드 계정을 새로 만들면 설정한 비밀번호의 암호화 값을 계정에 저장한다")
    void 시드_계정을_새로_만들면_설정한_비밀번호의_암호화_값을_계정에_저장한다() {
        // given
        String configured = "configured-seed-value";
        ReflectionTestUtils.setField(initializer, "seedPassword", configured);
        given(passwordEncoder.encode(configured)).willReturn("encoded-seed-value");
        given(familyRepository.save(any(Family.class))).willAnswer(returnsFirstArg());
        given(memberRepository.save(any(Member.class))).willAnswer(returnsFirstArg());
        given(medicineRepository.save(any(Medicine.class))).willAnswer(returnsFirstArg());

        // when
        initializer.run();

        // then
        ArgumentCaptor<LocalAccount> accounts = ArgumentCaptor.forClass(LocalAccount.class);
        verify(localAccountRepository, atLeastOnce()).save(accounts.capture());
        assertThat(accounts.getAllValues()).hasSize(4)
                .allSatisfy(account -> assertThat(account.getPassword()).isEqualTo("encoded-seed-value"));
        assertThat(appender.list).noneSatisfy(
                event -> assertThat(event.getFormattedMessage()).contains(configured));
    }
}
