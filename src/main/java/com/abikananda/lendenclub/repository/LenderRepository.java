package com.abikananda.lendenclub.repository;

import com.abikananda.lendenclub.entity.Lender;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.Optional;

public interface LenderRepository extends JpaRepository<Lender, Long> {
    Optional<Lender> findByExternalLenderId(String externalLenderId);
    Optional<Lender> findByUsername(String username);
    Optional<Lender> findFirstByActiveTrue();

    /** Serializes portfolio-cap checks for one lender across concurrent sessions. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from Lender l where l.id = :id")
    Optional<Lender> lockByIdForUpdate(@Param("id") Long id);
}
