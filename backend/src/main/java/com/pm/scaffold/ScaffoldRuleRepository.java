package com.pm.scaffold;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ScaffoldRuleRepository extends JpaRepository<ScaffoldRule, String> {
    List<ScaffoldRule> findAllByOrderBySortOrderAsc();
}
