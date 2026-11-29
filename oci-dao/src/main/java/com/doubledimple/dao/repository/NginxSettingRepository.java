package com.doubledimple.dao.repository;

import com.doubledimple.dao.entity.NginxSetting;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface NginxSettingRepository extends JpaRepository<NginxSetting, Long> {

    Optional<NginxSetting> findBySettingKey(String settingKey);
}
