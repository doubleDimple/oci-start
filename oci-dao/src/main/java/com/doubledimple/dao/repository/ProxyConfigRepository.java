package com.doubledimple.dao.repository;

import com.doubledimple.dao.entity.ProxyConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ProxyConfigRepository extends JpaRepository<ProxyConfig, Long>, JpaSpecificationExecutor<ProxyConfig> {

    /** 找到所有引用此证书的站点：删除证书前做引用检查、续期后判断是否需要重新生效 */
    List<ProxyConfig> findBySslCertificateId(Long sslCertificateId);
}
