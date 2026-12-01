package com.dasarath.clg_events_backend.service;

import com.dasarath.clg_events_backend.dto.auth.UserProfileDto;
import com.dasarath.clg_events_backend.entity.User;
import com.dasarath.clg_events_backend.enums.Role;
import com.dasarath.clg_events_backend.repository.UserRepository;
import com.dasarath.clg_events_backend.security.SecurityUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class UserService {

    private final UserRepository userRepository;
    private final Set<String> superAdminEmails;

    public UserService(
            UserRepository userRepository,
            @Value("${app.admin.super-admin-emails:${app.admin.super-admin-email:cdasarath2006@gmail.com}}") String superAdminEmailsRaw
    ) {
        this.userRepository = userRepository;
        this.superAdminEmails = parseSuperAdminEmails(superAdminEmailsRaw);
    }

    private static Set<String> parseSuperAdminEmails(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Reconcile database SUPER_ADMIN roles with the configured allowlist at startup
     * so notifications and admin queries reflect removed/added emails before next login.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void reconcileSuperAdminRolesOnStartup() {
        List<User> currentSuperAdmins = userRepository.findByRole(Role.SUPER_ADMIN);
        for (User admin : currentSuperAdmins) {
            if (!isSuperAdminEmail(admin.getEmail())) {
                admin.setRole(Role.STUDENT);
                admin.setUpdatedAt(Instant.now());
                userRepository.save(admin);
            }
        }
        for (String email : superAdminEmails) {
            userRepository.findByEmailIgnoreCase(email).ifPresent(user -> {
                if (user.getRole() != Role.SUPER_ADMIN) {
                    user.setRole(Role.SUPER_ADMIN);
                    user.setUpdatedAt(Instant.now());
                    userRepository.save(user);
                }
            });
        }
    }

    /**
     * Synchronize / Provision user entity from verified Neon Auth JWT token
     */
    @Transactional
    public User syncUserFromJwt(Jwt jwt) {
        String userId = jwt.getSubject();
        if (userId == null) {
            userId = jwt.getClaimAsString("id");
        }

        String email = jwt.getClaimAsString("email");
        String name = jwt.getClaimAsString("name");
        String image = jwt.getClaimAsString("image");

        if (email == null) {
            email = "user_" + userId + "@example.com";
        }

        Role role = isSuperAdminEmail(email) ? Role.SUPER_ADMIN : Role.STUDENT;

        Optional<User> existingUserOpt = userRepository.findById(userId);
        if (existingUserOpt.isPresent()) {
            return syncExistingUser(existingUserOpt.get(), email, name, image);
        }

        // Check if user exists by email with a different ID (e.g. from initial seed data)
        Optional<User> userByEmailOpt = userRepository.findByEmailIgnoreCase(email);
        if (userByEmailOpt.isPresent()) {
            User existing = userByEmailOpt.get();
            String oldId = existing.getId();
            User user;
            if (!oldId.equals(userId)) {
                // Safely update user ID in database via native SQL to prevent Hibernate identifier mutation error
                userRepository.updateUserId(oldId, userId);
                user = userRepository.findById(userId).orElse(new User(userId, email, name, image, role));
            } else {
                user = existing;
            }
            return syncExistingUser(user, email, name, image);
        }

        User user = new User(userId, email, name, image, role);
        return userRepository.save(user);
    }

    private User syncExistingUser(User user, String email, String name, String image) {
        user.setEmail(email);
        if (name != null && !name.isBlank()) {
            user.setDisplayName(name);
        }
        if (image != null && !image.isBlank()) {
            user.setPhotoUrl(image);
        }
        if (isSuperAdminEmail(email)) {
            user.setRole(Role.SUPER_ADMIN);
        } else if (user.getRole() == Role.SUPER_ADMIN) {
            user.setRole(Role.STUDENT);
        }
        user.setUpdatedAt(Instant.now());
        return userRepository.save(user);
    }

    @Transactional
    public User getUserById(String id) {
        return userRepository.findById(id).orElseGet(() -> {
            String email = SecurityUtils.getCurrentUserEmail();
            if (email == null || email.isBlank()) {
                email = id + "@campus.edu";
            }
            return getOrCreateUser(id, email, email.split("@")[0], null);
        });
    }

    @Transactional
    public User getOrCreateUser(String id, String email, String name, String image) {
        return userRepository.findById(id).orElseGet(() -> {
            String resolvedEmail = (email != null && !email.isBlank()) ? email : (id + "@campus.edu");
            return userRepository.findByEmail(resolvedEmail).map(existing -> {
                if (!existing.getId().equals(id)) {
                    userRepository.updateUserId(existing.getId(), id);
                    return userRepository.findById(id).orElse(existing);
                }
                return existing;
            }).orElseGet(() -> {
                Role role = isSuperAdminEmail(resolvedEmail) ? Role.SUPER_ADMIN : Role.STUDENT;
                User newUser = new User(
                        id,
                        resolvedEmail,
                        (name != null && !name.isBlank()) ? name : resolvedEmail.split("@")[0],
                        image,
                        role
                );
                return userRepository.save(newUser);
            });
        });
    }

    @Transactional(readOnly = true)
    public User getUserByEmail(String email) {
        return userRepository.findByEmail(email).orElseGet(() -> {
            String id = "usr_" + System.currentTimeMillis();
            return getOrCreateUser(id, email, email.split("@")[0], null);
        });
    }

    @Transactional(readOnly = true)
    public UserProfileDto getUserProfile(String userId) {
        User user = getUserById(userId);
        return toProfileDto(user);
    }

    public boolean isSuperAdminEmail(String email) {
        if (email == null || email.isBlank() || superAdminEmails.isEmpty()) {
            return false;
        }
        return superAdminEmails.contains(email.trim().toLowerCase(Locale.ROOT));
    }

    @Transactional(readOnly = true)
    public List<User> getSuperAdmins() {
        return userRepository.findByRole(Role.SUPER_ADMIN);
    }

    public UserProfileDto toProfileDto(User user) {
        return new UserProfileDto(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getPhotoUrl(),
                user.getRole()
        );
    }
}
