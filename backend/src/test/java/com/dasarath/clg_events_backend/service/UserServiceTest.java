package com.dasarath.clg_events_backend.service;

import com.dasarath.clg_events_backend.entity.User;
import com.dasarath.clg_events_backend.enums.Role;
import com.dasarath.clg_events_backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    private UserService userService;

    @BeforeEach
    void setUp() {
        userService = new UserService(
                userRepository,
                " PrimaryAdmin@Example.com , second.admin@example.com , "
        );
    }

    private Jwt buildJwt(String subject, String email, String name) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "EdDSA")
                .subject(subject)
                .claim("email", email)
                .claim("name", name)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
    }

    @Test
    void isSuperAdminEmail_matchesMultipleConfiguredEmailsCaseInsensitively() {
        assertThat(userService.isSuperAdminEmail("primaryadmin@example.com")).isTrue();
        assertThat(userService.isSuperAdminEmail(" SECOND.ADMIN@EXAMPLE.COM ")).isTrue();
        assertThat(userService.isSuperAdminEmail("student@example.com")).isFalse();
        assertThat(userService.isSuperAdminEmail(null)).isFalse();
        assertThat(userService.isSuperAdminEmail("   ")).isFalse();
    }

    @Test
    void syncUserFromJwt_promotesNewUserInAllowlistToSuperAdmin() {
        Jwt jwt = buildJwt("usr-2", "second.admin@example.com", "Second Admin");
        when(userRepository.findById("usr-2")).thenReturn(Optional.empty());
        when(userRepository.findByEmailIgnoreCase("second.admin@example.com")).thenReturn(Optional.empty());
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.syncUserFromJwt(jwt);

        assertThat(saved.getRole()).isEqualTo(Role.SUPER_ADMIN);
        assertThat(saved.getEmail()).isEqualTo("second.admin@example.com");
    }

    @Test
    void syncUserFromJwt_demotesRemovedSuperAdminBackToStudent() {
        User existing = new User("usr-removed", "removed.admin@example.com", "Former Admin", null, Role.SUPER_ADMIN);
        Jwt jwt = buildJwt("usr-removed", "removed.admin@example.com", "Former Admin");

        when(userRepository.findById("usr-removed")).thenReturn(Optional.of(existing));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.syncUserFromJwt(jwt);

        assertThat(saved.getRole()).isEqualTo(Role.STUDENT);
    }

    @Test
    void syncUserFromJwt_demotesRemovedSuperAdminMatchedByEmailWithUpdatedId() {
        User placeholder = new User("old-id", "removed.admin@example.com", "Former Admin", null, Role.SUPER_ADMIN);
        User migrated = new User("new-neon-id", "removed.admin@example.com", "Former Admin", null, Role.SUPER_ADMIN);
        Jwt jwt = buildJwt("new-neon-id", "removed.admin@example.com", "Former Admin");

        when(userRepository.findById("new-neon-id"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(migrated));
        when(userRepository.findByEmailIgnoreCase("removed.admin@example.com")).thenReturn(Optional.of(placeholder));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.syncUserFromJwt(jwt);

        verify(userRepository).updateUserId("old-id", "new-neon-id");
        assertThat(saved.getRole()).isEqualTo(Role.STUDENT);
    }

    @Test
    void syncUserFromJwt_preservesExistingOrganizerRole() {
        User organizer = new User("usr-org", "org@example.com", "Organizer", null, Role.ORGANIZER);
        Jwt jwt = buildJwt("usr-org", "org@example.com", "Organizer");

        when(userRepository.findById("usr-org")).thenReturn(Optional.of(organizer));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        User saved = userService.syncUserFromJwt(jwt);

        assertThat(saved.getRole()).isEqualTo(Role.ORGANIZER);
    }

    @Test
    void reconcileSuperAdminRolesOnStartup_demotesRemovedAndPromotesConfigured() {
        User staleAdmin = new User("usr-1", "stale@example.com", "Stale", null, Role.SUPER_ADMIN);
        User keptAdmin = new User("usr-2", "primaryadmin@example.com", "Primary", null, Role.SUPER_ADMIN);
        User newlyPromoted = new User("usr-3", "second.admin@example.com", "Second", null, Role.STUDENT);

        when(userRepository.findByRole(Role.SUPER_ADMIN)).thenReturn(List.of(staleAdmin, keptAdmin));
        when(userRepository.findByEmailIgnoreCase("primaryadmin@example.com")).thenReturn(Optional.of(keptAdmin));
        when(userRepository.findByEmailIgnoreCase("second.admin@example.com")).thenReturn(Optional.of(newlyPromoted));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        userService.reconcileSuperAdminRolesOnStartup();

        ArgumentCaptor<User> savedCaptor = ArgumentCaptor.forClass(User.class);
        verify(userRepository, times(2)).save(savedCaptor.capture());

        assertThat(staleAdmin.getRole()).isEqualTo(Role.STUDENT);
        assertThat(keptAdmin.getRole()).isEqualTo(Role.SUPER_ADMIN);
        assertThat(newlyPromoted.getRole()).isEqualTo(Role.SUPER_ADMIN);
    }
}
