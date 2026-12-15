package com.liche.qqagent.memory;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MemoryWeeklyReportRepository extends JpaRepository<MemoryWeeklyReport, Long> {

    java.util.Optional<MemoryWeeklyReport> findTopByUserIdOrderByCreatedAtDesc(String userId);

    List<MemoryWeeklyReport> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);
}
