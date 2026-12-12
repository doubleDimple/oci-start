package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.database.Database;
import com.oracle.bmc.database.model.AutonomousDatabase;
import com.oracle.bmc.database.model.AutonomousDatabaseConnectionStrings;
import com.oracle.bmc.database.model.AutonomousDatabaseConnectionUrls;
import com.oracle.bmc.database.model.AutonomousDatabaseSummary;
import com.oracle.bmc.database.model.CreateAutonomousDatabaseBase;
import com.oracle.bmc.database.requests.CreateAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.DeleteAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.ListAutonomousDatabasesRequest;
import com.oracle.bmc.database.requests.RestartAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.StartAutonomousDatabaseRequest;
import com.oracle.bmc.database.requests.StopAutonomousDatabaseRequest;
import com.oracle.bmc.database.responses.CreateAutonomousDatabaseResponse;
import com.oracle.bmc.database.responses.DeleteAutonomousDatabaseResponse;
import com.oracle.bmc.database.responses.ListAutonomousDatabasesResponse;
import com.oracle.bmc.database.responses.RestartAutonomousDatabaseResponse;
import com.oracle.bmc.database.responses.StartAutonomousDatabaseResponse;
import com.oracle.bmc.database.responses.StopAutonomousDatabaseResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciAutonomousDbServiceTest {

    private TenantRepository tenantRepository;
    private Database dbClient;
    private OciAutonomousDbService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        dbClient = mock(Database.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        Tenant tenant = new Tenant();
        tenant.setId(71L);
        tenant.setUserName("phoenix-free");
        tenant.setRegion("us-phoenix-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");

        when(tenantRepository.findById(71L)).thenReturn(Optional.of(tenant));
        service = new OciAutonomousDbService(tenantRepository, t -> provider, p -> dbClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getOverviewListsActiveFreeTierAdbAndUrls() {
        AutonomousDatabaseSummary freeDb = AutonomousDatabaseSummary.builder()
                .id("ocid1.autonomousdatabase.oc1..db1")
                .displayName("Free ATP DB")
                .dbName("FREEATP01")
                .dbWorkload(AutonomousDatabaseSummary.DbWorkload.Oltp)
                .dbVersion("23ai")
                .isFreeTier(true)
                .computeModel(AutonomousDatabaseSummary.ComputeModel.Ecpu)
                .computeCount(2.0f)
                .dataStorageSizeInGBs(20)
                .lifecycleState(AutonomousDatabaseSummary.LifecycleState.Available)
                .connectionUrls(AutonomousDatabaseConnectionUrls.builder()
                        .sqlDevWebUrl("https://sqldev.example.oraclecloud.com")
                        .apexUrl("https://apex.example.oraclecloud.com")
                        .build())
                .connectionStrings(AutonomousDatabaseConnectionStrings.builder()
                        .high("freeatp01_high")
                        .low("freeatp01_low")
                        .build())
                .timeCreated(new Date())
                .build();

        AutonomousDatabaseSummary terminated = AutonomousDatabaseSummary.builder()
                .id("ocid1.autonomousdatabase.oc1..db2")
                .displayName("Old DB")
                .lifecycleState(AutonomousDatabaseSummary.LifecycleState.Terminated)
                .build();

        when(dbClient.listAutonomousDatabases(any(ListAutonomousDatabasesRequest.class))).thenReturn(
                ListAutonomousDatabasesResponse.builder().items(Arrays.asList(freeDb, terminated)).build()
        );

        Map<String, Object> overview = service.getOverview(71L);
        assertEquals(1, overview.get("totalCount"));
        assertEquals(1, overview.get("availableCount"));
        assertEquals(1, overview.get("freeTierCount"));

        List<Map<String, Object>> dbs = (List<Map<String, Object>>) overview.get("databases");
        assertEquals("FREEATP01", dbs.get(0).get("dbName"));
        assertEquals("https://sqldev.example.oraclecloud.com", dbs.get(0).get("sqlDevWebUrl"));
    }

    @Test
    void createLifecycleAndValidationWorkEndToEnd() {
        when(dbClient.createAutonomousDatabase(any(CreateAutonomousDatabaseRequest.class))).thenReturn(
                CreateAutonomousDatabaseResponse.builder()
                        .opcWorkRequestId("wr-adb-1")
                        .autonomousDatabase(AutonomousDatabase.builder()
                                .id("ocid1.autonomousdatabase.oc1..db9")
                                .displayName("My Free JSON DB")
                                .dbName("MYJSONDB1")
                                .lifecycleState(AutonomousDatabase.LifecycleState.Provisioning)
                                .build())
                        .build()
        );

        Map<String, Object> created = service.createDatabase(
                71L, "My Free JSON DB", "MYJSONDB1", "AJD",
                "StrongPass1234", true, true, null);
        assertEquals("ocid1.autonomousdatabase.oc1..db9", created.get("id"));
        assertEquals(Boolean.TRUE, created.get("isFreeTier"));

        ArgumentCaptor<CreateAutonomousDatabaseRequest> cap = ArgumentCaptor.forClass(CreateAutonomousDatabaseRequest.class);
        verify(dbClient).createAutonomousDatabase(cap.capture());
        assertEquals(CreateAutonomousDatabaseBase.DbWorkload.Ajd,
                cap.getValue().getCreateAutonomousDatabaseDetails().getDbWorkload());
        assertEquals(Boolean.TRUE, cap.getValue().getCreateAutonomousDatabaseDetails().getIsFreeTier());

        when(dbClient.startAutonomousDatabase(any(StartAutonomousDatabaseRequest.class)))
                .thenReturn(StartAutonomousDatabaseResponse.builder().build());
        when(dbClient.stopAutonomousDatabase(any(StopAutonomousDatabaseRequest.class)))
                .thenReturn(StopAutonomousDatabaseResponse.builder().build());
        when(dbClient.restartAutonomousDatabase(any(RestartAutonomousDatabaseRequest.class)))
                .thenReturn(RestartAutonomousDatabaseResponse.builder().build());
        when(dbClient.deleteAutonomousDatabase(any(DeleteAutonomousDatabaseRequest.class)))
                .thenReturn(DeleteAutonomousDatabaseResponse.builder().build());

        service.startDatabase(71L, "ocid1.autonomousdatabase.oc1..db9");
        service.stopDatabase(71L, "ocid1.autonomousdatabase.oc1..db9");
        service.restartDatabase(71L, "ocid1.autonomousdatabase.oc1..db9");
        service.deleteDatabase(71L, "ocid1.autonomousdatabase.oc1..db9");

        verify(dbClient).startAutonomousDatabase(any(StartAutonomousDatabaseRequest.class));
        verify(dbClient).stopAutonomousDatabase(any(StopAutonomousDatabaseRequest.class));
        verify(dbClient).restartAutonomousDatabase(any(RestartAutonomousDatabaseRequest.class));
        verify(dbClient).deleteAutonomousDatabase(any(DeleteAutonomousDatabaseRequest.class));

        // Validation guards
        assertThrows(IllegalArgumentException.class, () ->
                service.createDatabase(71L, "Bad Name", "123_bad", "OLTP", "StrongPass1234", true, true, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createDatabase(71L, "Weak Pass", "GOODDB1", "OLTP", "short1A", true, true, null));
        assertThrows(IllegalArgumentException.class, () ->
                service.createDatabase(71L, "Admin Pass", "GOODDB1", "OLTP", "MyAdminPass123", true, true, null));
    }
}
