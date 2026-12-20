package com.abikananda.lendenclub.service;

import com.abikananda.lendenclub.entity.BorrowerProfile;
import com.abikananda.lendenclub.exception.ResourceNotFoundException;
import com.abikananda.lendenclub.repository.BorrowerProfileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.text.Normalizer;
import java.util.Objects;

@Service
public class BorrowerIdentityService {

    private static final Logger log = LoggerFactory.getLogger(BorrowerIdentityService.class);

    private final BorrowerProfileRepository repository;
    private final BorrowerProfileCreator profileCreator;

    public BorrowerIdentityService(BorrowerProfileRepository repository,
                                   BorrowerProfileCreator profileCreator) {
        this.repository = repository;
        this.profileCreator = profileCreator;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BorrowerProfile resolveOrCreate(String borrowerName,
                                           String gender,
                                           String borrowerType,
                                           Integer age) {
        return resolveOrCreateAt(borrowerName, gender, borrowerType, age,
                OffsetDateTime.now(ZoneOffset.UTC));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BorrowerProfile resolveOrCreateAt(String borrowerName,
                                             String gender,
                                             String borrowerType,
                                             Integer age,
                                             OffsetDateTime observedAt) {
        String normalizedName = normalizeName(borrowerName);
        String normalizedGender = normalizeOptional(gender);
        String normalizedBorrowerType = normalizeOptional(borrowerType);
        OffsetDateTime seenAt = observedAt == null ? OffsetDateTime.now(ZoneOffset.UTC) : observedAt;
        Integer estimatedBirthYear = estimateBirthYear(age, seenAt.getYear());

        List<BorrowerProfile> candidates = repository.findByNormalizedName(normalizedName).stream()
                .filter(profile -> optionalIdentityCompatible(normalizedGender, profile.getGenderNormalized()))
                .filter(profile -> Objects.equals(normalizedBorrowerType, profile.getBorrowerTypeNormalized()))
                .filter(profile -> birthYearCompatible(estimatedBirthYear, profile.getBirthYearEstimate()))
                .toList();

        if (candidates.size() == 1) {
            BorrowerProfile profile = candidates.get(0);
            if (profile.getLastSeenAt() == null || seenAt.isAfter(profile.getLastSeenAt())) {
                profile.setDisplayName(borrowerName.trim());
                profile.setLastSeenAt(seenAt);
            }
            if (profile.getGenderNormalized() == null) profile.setGenderNormalized(normalizedGender);
            if (profile.getBorrowerTypeNormalized() == null) profile.setBorrowerTypeNormalized(normalizedBorrowerType);
            if (profile.getBirthYearEstimate() == null) profile.setBirthYearEstimate(estimatedBirthYear);
            return repository.save(profile);
        }

        if (candidates.size() > 1) {
            log.warn("Ambiguous borrower identity name={} gender={} borrowerType={} estimatedBirthYear={} candidateCount={}; creating separate profile",
                    borrowerName, normalizedGender, normalizedBorrowerType, estimatedBirthYear, candidates.size());
        }

        return profileCreator.create(publicId -> BorrowerProfile.builder()
                .publicId(publicId)
                .displayName(borrowerName.trim())
                .normalizedName(normalizedName)
                .genderNormalized(normalizedGender)
                .borrowerTypeNormalized(normalizedBorrowerType)
                .birthYearEstimate(estimatedBirthYear)
                .totalLent(BigDecimal.ZERO)
                .successfulInvestmentCount(0L)
                .lastSeenAt(seenAt)
                .build());
    }

    @Transactional
    public BorrowerProfile lockForExposureCheck(BorrowerProfile profile) {
        if (profile == null || profile.getId() == null) {
            throw new IllegalStateException("Borrower identity is required for exposure validation");
        }
        return repository.findByIdForUpdate(profile.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Borrower profile not found: " + profile.getId()));
    }

    @Transactional
    public BorrowerProfile recordSuccessfulInvestment(BorrowerProfile profile, BigDecimal amount) {
        if (profile == null || profile.getId() == null || amount == null) return profile;

        BorrowerProfile locked = repository.findByIdForUpdate(profile.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Borrower profile not found: " + profile.getId()));
        locked.setTotalLent(locked.getTotalLent().add(amount));
        locked.setSuccessfulInvestmentCount(locked.getSuccessfulInvestmentCount() + 1);
        locked.setLastLentAt(OffsetDateTime.now(ZoneOffset.UTC));
        return repository.save(locked);
    }

    @Transactional(readOnly = true)
    public BorrowerProfile getByPublicId(String publicId) {
        return repository.findByPublicId(publicId)
                .orElseThrow(() -> new ResourceNotFoundException("Borrower profile not found: " + publicId));
    }

    @Transactional(readOnly = true)
    public List<BorrowerProfile> findByName(String borrowerName) {
        return repository.findByNormalizedName(normalizeName(borrowerName));
    }

    static String normalizeName(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Borrower name is required for identity tracking");
        }
        return Normalizer.normalize(value, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .trim()
                .replaceAll("\\s+", " ");
    }

    static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static Integer estimateBirthYear(Integer age) {
        return estimateBirthYear(age, Year.now(ZoneOffset.UTC).getValue());
    }

    static Integer estimateBirthYear(Integer age, int observationYear) {
        if (age == null || age <= 0) return null;
        return observationYear - age;
    }

    private static boolean birthYearCompatible(Integer observed, Integer stored) {
        if (observed == null || stored == null) return observed == null && stored == null;
        return Math.abs(observed - stored) <= 1;
    }

    private static boolean optionalIdentityCompatible(String observed, String stored) {
        return observed == null || stored == null || Objects.equals(observed, stored);
    }
}
