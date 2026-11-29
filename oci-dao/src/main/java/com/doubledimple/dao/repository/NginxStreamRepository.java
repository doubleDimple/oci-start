package com.doubledimple.dao.repository;

import com.doubledimple.dao.entity.NginxStream;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface NginxStreamRepository extends JpaRepository<NginxStream, Long> {
}
