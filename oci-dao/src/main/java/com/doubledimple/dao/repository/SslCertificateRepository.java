package com.doubledimple.dao.repository;

import com.doubledimple.dao.entity.SslCertificate;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface SslCertificateRepository extends JpaRepository<SslCertificate, Long>, JpaSpecificationExecutor<SslCertificate> {

    @Query("SELECT s FROM SslCertificate s WHERE s.autoRenew = true AND s.expireDate <= :date " +
            "AND s.status IN ('VALID', 'EXPIRING_SOON', 'EXPIRED') " +
            "ORDER BY s.expireDate ASC")
    List<SslCertificate> findCertificatesForAutoRenewal(LocalDateTime date);

}
