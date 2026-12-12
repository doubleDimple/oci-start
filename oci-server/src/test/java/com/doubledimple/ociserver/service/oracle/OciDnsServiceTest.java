package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.dns.Dns;
import com.oracle.bmc.dns.model.Nameserver;
import com.oracle.bmc.dns.model.Record;
import com.oracle.bmc.dns.model.RecordCollection;
import com.oracle.bmc.dns.model.RecordOperation;
import com.oracle.bmc.dns.model.Scope;
import com.oracle.bmc.dns.model.Zone;
import com.oracle.bmc.dns.model.ZoneSummary;
import com.oracle.bmc.dns.requests.CreateZoneRequest;
import com.oracle.bmc.dns.requests.DeleteZoneRequest;
import com.oracle.bmc.dns.requests.GetZoneRecordsRequest;
import com.oracle.bmc.dns.requests.GetZoneRequest;
import com.oracle.bmc.dns.requests.ListZonesRequest;
import com.oracle.bmc.dns.requests.PatchZoneRecordsRequest;
import com.oracle.bmc.dns.responses.CreateZoneResponse;
import com.oracle.bmc.dns.responses.DeleteZoneResponse;
import com.oracle.bmc.dns.responses.GetZoneRecordsResponse;
import com.oracle.bmc.dns.responses.GetZoneResponse;
import com.oracle.bmc.dns.responses.ListZonesResponse;
import com.oracle.bmc.dns.responses.PatchZoneRecordsResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.Collections;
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

class OciDnsServiceTest {

    private TenantRepository tenantRepository;
    private Dns dnsClient;
    private OciDnsService service;

    @BeforeEach
    void setUp() {
        tenantRepository = mock(TenantRepository.class);
        dnsClient = mock(Dns.class);
        SimpleAuthenticationDetailsProvider provider = mock(SimpleAuthenticationDetailsProvider.class);

        Tenant tenant = new Tenant();
        tenant.setId(61L);
        tenant.setUserName("tokyo-dns");
        tenant.setRegion("ap-tokyo-1");
        tenant.setTenancy("ocid1.tenancy.oc1..aaaa");

        when(tenantRepository.findById(61L)).thenReturn(Optional.of(tenant));
        service = new OciDnsService(tenantRepository, t -> provider, p -> dnsClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listZonesAndGetZoneRecordsReturnNameserversAndRecords() {
        ZoneSummary active = ZoneSummary.builder()
                .id("ocid1.dns-zone.oc1..z1")
                .name("example.com")
                .zoneType(ZoneSummary.ZoneType.Primary)
                .scope(Scope.Global)
                .lifecycleState(ZoneSummary.LifecycleState.Active)
                .timeCreated(new Date())
                .build();
        ZoneSummary deleted = ZoneSummary.builder()
                .id("ocid1.dns-zone.oc1..z2")
                .name("old.com")
                .lifecycleState(ZoneSummary.LifecycleState.Deleted)
                .build();
        when(dnsClient.listZones(any(ListZonesRequest.class))).thenReturn(
                ListZonesResponse.builder().items(Arrays.asList(active, deleted)).build()
        );

        Map<String, Object> zonesRes = service.listZones(61L);
        assertEquals(1, zonesRes.get("totalCount"));
        assertEquals(1, zonesRes.get("activeCount"));

        when(dnsClient.getZone(any(GetZoneRequest.class))).thenReturn(
                GetZoneResponse.builder()
                        .zone(Zone.builder()
                                .id("ocid1.dns-zone.oc1..z1")
                                .name("example.com")
                                .nameservers(Collections.singletonList(
                                        Nameserver.builder().hostname("ns1.p201.dns.oraclecloud.net").build()))
                                .build())
                        .build()
        );
        when(dnsClient.getZoneRecords(any(GetZoneRecordsRequest.class))).thenReturn(
                GetZoneRecordsResponse.builder()
                        .recordCollection(RecordCollection.builder()
                                .items(Collections.singletonList(Record.builder()
                                        .domain("www.example.com")
                                        .rtype("A")
                                        .ttl(300)
                                        .rdata("1.2.3.4")
                                        .recordHash("hash-1")
                                        .isProtected(false)
                                        .build()))
                                .build())
                        .build()
        );

        Map<String, Object> recRes = service.getZoneRecords(61L, "example.com", "ALL", null);
        List<String> ns = (List<String>) recRes.get("nameservers");
        assertEquals(1, ns.size());
        assertEquals("ns1.p201.dns.oraclecloud.net", ns.get(0));
        assertEquals(1, recRes.get("totalRecords"));
    }

    @Test
    void createZoneAddAndDeleteRecordsValidateAndPatch() {
        when(dnsClient.createZone(any(CreateZoneRequest.class))).thenReturn(
                CreateZoneResponse.builder()
                        .zone(Zone.builder()
                                .id("ocid1.dns-zone.oc1..z9")
                                .name("demo.org")
                                .lifecycleState(Zone.LifecycleState.Active)
                                .build())
                        .build()
        );
        Map<String, Object> created = service.createZone(61L, "DEMO.ORG.");
        assertEquals("demo.org", created.get("name"));

        when(dnsClient.patchZoneRecords(any(PatchZoneRecordsRequest.class)))
                .thenReturn(PatchZoneRecordsResponse.builder().build());

        Map<String, Object> added = service.addRecord(61L, "demo.org", "demo.org", "api", "A", 300, "10.20.30.40");
        assertEquals("api.demo.org", added.get("domain"));

        ArgumentCaptor<PatchZoneRecordsRequest> cap = ArgumentCaptor.forClass(PatchZoneRecordsRequest.class);
        verify(dnsClient).patchZoneRecords(cap.capture());
        assertEquals(RecordOperation.Operation.Add,
                cap.getValue().getPatchZoneRecordsDetails().getItems().get(0).getOperation());

        service.deleteRecord(61L, "demo.org", "api.demo.org", "A", "10.20.30.40", "hash-xyz");
        when(dnsClient.deleteZone(any(DeleteZoneRequest.class))).thenReturn(DeleteZoneResponse.builder().build());
        service.deleteZone(61L, "demo.org");
        verify(dnsClient).deleteZone(any(DeleteZoneRequest.class));

        assertEquals("demo.org", OciDnsService.resolveFqdn("@", "demo.org"));
        assertEquals("sub.demo.org", OciDnsService.resolveFqdn("sub", "demo.org"));
        assertThrows(IllegalArgumentException.class, () -> service.createZone(61L, "not a domain"));
        assertThrows(IllegalArgumentException.class, () ->
                service.addRecord(61L, "demo.org", "demo.org", "api", "INVALID", 300, "1.1.1.1"));
    }
}
