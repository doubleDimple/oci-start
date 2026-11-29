package com.doubledimple.dao.repository;

import com.doubledimple.dao.entity.NginxConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface NginxConfigRepository extends JpaRepository<NginxConfig, Long>, JpaSpecificationExecutor<NginxConfig> {

    /** 旧版本可能遗留多条 is_current=true，用 List 避免 IncorrectResultSize */
    List<NginxConfig> findAllByIsCurrentTrue();

    Optional<NginxConfig> findFirstByOrderByConfigVersionDesc();

    List<NginxConfig> findTop50ByOrderByConfigVersionDescIdDesc();

    Optional<NginxConfig> findFirstByIdLessThanOrderByIdDesc(Long id);
}
