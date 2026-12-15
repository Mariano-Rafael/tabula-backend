package com.tabula.tabula_backend.identity.repository;

import com.tabula.tabula_backend.identity.model.IdentityGuard;
import org.springframework.data.jpa.repository.*;

public interface IdentityGuardRepository extends JpaRepository<IdentityGuard, Integer> {
    @Query(value = "SELECT * FROM identity_guard WHERE id = 1 FOR UPDATE", nativeQuery = true)
    IdentityGuard lockAccountChanges();
}
