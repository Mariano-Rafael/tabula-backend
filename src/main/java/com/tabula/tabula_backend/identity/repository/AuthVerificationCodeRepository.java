package com.tabula.tabula_backend.identity.repository;

import com.tabula.tabula_backend.identity.model.AuthVerificationCode;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AuthVerificationCodeRepository extends JpaRepository<AuthVerificationCode, String> {
    Optional<AuthVerificationCode> findFirstByEmailAndPurposeAndConsumedAtIsNullOrderByCreatedAtDesc(String email, String purpose);

    void deleteByEmailAndPurposeAndConsumedAtIsNull(String email, String purpose);
}
