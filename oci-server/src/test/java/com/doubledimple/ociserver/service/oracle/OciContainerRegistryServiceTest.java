package com.doubledimple.ociserver.service.oracle;

import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.service.permissions.OciPermissionDeniedException;
import com.oracle.bmc.artifacts.Artifacts;
import com.oracle.bmc.artifacts.model.ContainerConfiguration;
import com.oracle.bmc.artifacts.model.ContainerImageCollection;
import com.oracle.bmc.artifacts.model.ContainerImageSummary;
import com.oracle.bmc.artifacts.model.ContainerRepository;
import com.oracle.bmc.artifacts.model.ContainerRepositoryCollection;
import com.oracle.bmc.artifacts.model.ContainerRepositorySummary;
import com.oracle.bmc.artifacts.requests.CreateContainerRepositoryRequest;
import com.oracle.bmc.artifacts.requests.DeleteContainerImageRequest;
import com.oracle.bmc.artifacts.requests.DeleteContainerRepositoryRequest;
import com.oracle.bmc.artifacts.requests.GetContainerConfigurationRequest;
import com.oracle.bmc.artifacts.requests.ListContainerImagesRequest;
import com.oracle.bmc.artifacts.requests.ListContainerRepositoriesRequest;
import com.oracle.bmc.artifacts.responses.CreateContainerRepositoryResponse;
import com.oracle.bmc.artifacts.responses.GetContainerConfigurationResponse;
import com.oracle.bmc.artifacts.responses.ListContainerImagesResponse;
import com.oracle.bmc.artifacts.responses.ListContainerRepositoriesResponse;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OciContainerRegistryServiceTest {

    @Test
    void overviewResolvesRegionKeyEndpointAndAggregatesRepos() {
        TenantRepository repo = mock(TenantRepository.class);
        Artifacts client = mock(Artifacts.class);
        Tenant tenant = sampleTenant(10L, "us-sanjose-1", null, null);
        when(repo.findById(10L)).thenReturn(Optional.of(tenant));

        when(client.getContainerConfiguration(any(GetContainerConfigurationRequest.class)))
                .thenReturn(GetContainerConfigurationResponse.builder()
                        .containerConfiguration(ContainerConfiguration.builder()
                                .namespace("axdemo123")
                                .isRepositoryCreatedOnFirstPush(true)
                                .build())
                        .build());

        ContainerRepositorySummary pubRepo = ContainerRepositorySummary.builder()
                .id("ocid1.containerrepo.oc1.us-sanjose-1.aaa")
                .displayName("app/web")
                .namespace("axdemo123")
                .isPublic(true)
                .imageCount(3)
                .layerCount(10)
                .layersSizeInBytes(250_000_000L)
                .billableSizeInGBs(1L)
                .lifecycleState(ContainerRepository.LifecycleState.Available)
                .timeCreated(new Date())
                .build();
        ContainerRepositorySummary privRepo = ContainerRepositorySummary.builder()
                .id("ocid1.containerrepo.oc1.us-sanjose-1.bbb")
                .displayName("internal/api")
                .namespace("axdemo123")
                .isPublic(false)
                .imageCount(2)
                .layerCount(8)
                .layersSizeInBytes(150_000_000L)
                .billableSizeInGBs(0L)
                .lifecycleState(ContainerRepository.LifecycleState.Available)
                .timeCreated(new Date())
                .build();

        when(client.listContainerRepositories(any(ListContainerRepositoriesRequest.class)))
                .thenReturn(ListContainerRepositoriesResponse.builder()
                        .containerRepositoryCollection(ContainerRepositoryCollection.builder()
                                .items(Arrays.asList(pubRepo, privRepo))
                                .imageCount(5)
                                .layerCount(18)
                                .layersSizeInBytes(400_000_000L)
                                .repositoryCount(2)
                                .build())
                        .build());

        OciContainerRegistryService service = new OciContainerRegistryService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> overview = service.getOverview(10L);
        assertEquals("ocid1.tenancy.oc1..example", overview.get("tenancyId"));
        assertEquals("sjc", overview.get("regionKey"));
        assertEquals("sjc.ocir.io", overview.get("registryEndpoint"));
        assertEquals("sjc", OciContainerRegistryService.resolveRegionKey("圣何塞"));
        assertEquals("axdemo123", overview.get("namespace"));
        assertEquals(Boolean.TRUE, overview.get("isRepositoryCreatedOnFirstPush"));

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) overview.get("summary");
        assertEquals(2, summary.get("repositoryCount"));
        assertEquals(1, summary.get("publicCount"));
        assertEquals(1, summary.get("privateCount"));
        assertEquals(5, summary.get("imageCount"));
        assertEquals(400_000_000L, summary.get("layersSizeInBytes"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> repos = (List<Map<String, Object>>) overview.get("repositories");
        assertEquals("sjc.ocir.io/axdemo123/app/web", repos.get(0).get("fullPath"));
    }

    @Test
    void listImagesBuildsPullReferenceAndCreateValidatesName() {
        TenantRepository repo = mock(TenantRepository.class);
        Artifacts client = mock(Artifacts.class);
        Tenant tenant = sampleTenant(11L, "ap-tokyo-1", null, null);
        when(repo.findById(11L)).thenReturn(Optional.of(tenant));

        when(client.listContainerImages(any(ListContainerImagesRequest.class)))
                .thenReturn(ListContainerImagesResponse.builder()
                        .containerImageCollection(ContainerImageCollection.builder()
                                .items(Collections.singletonList(ContainerImageSummary.builder()
                                        .id("ocid1.containerimage.oc1..img1")
                                        .displayName("app/web:v1.2")
                                        .repositoryId("repo-1")
                                        .repositoryName("app/web")
                                        .version("v1.2")
                                        .digest("sha256:abcdef123456")
                                        .timeCreated(new Date())
                                        .build()))
                                .build())
                        .build());

        when(client.createContainerRepository(any(CreateContainerRepositoryRequest.class)))
                .thenReturn(CreateContainerRepositoryResponse.builder()
                        .containerRepository(ContainerRepository.builder()
                                .id("ocid1.containerrepo.oc1..new1")
                                .displayName("demo/service")
                                .namespace("nrtdemo")
                                .isPublic(false)
                                .isImmutable(true)
                                .build())
                        .build());

        OciContainerRegistryService service = new OciContainerRegistryService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        Map<String, Object> imagesResp = service.listImages(11L, "repo-1", "app/web", "nrtdemo");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> images = (List<Map<String, Object>>) imagesResp.get("items");
        assertEquals(1, images.size());
        assertEquals("nrt.ocir.io/nrtdemo/app/web:v1.2", images.get(0).get("pullReference"));

        assertThrows(IllegalArgumentException.class,
                () -> service.createRepository(11L, "invalid name with spaces!", false, false, null));

        Map<String, Object> created = service.createRepository(11L, "Demo/Service", false, true, "# Readme");
        assertEquals("demo/service", created.get("displayName"));
        assertEquals("nrt.ocir.io/nrtdemo/demo/service", created.get("fullPath"));
        assertTrue((Boolean) created.get("isImmutable"));
    }

    @Test
    void managedTenantWithoutVolumeManageCannotMutateRegistry() {
        TenantRepository repo = mock(TenantRepository.class);
        Artifacts client = mock(Artifacts.class);
        Tenant readOnly = sampleTenant(12L, "us-phoenix-1", "managed-v1", "[\"BASIC_READ\"]");
        when(repo.findById(12L)).thenReturn(Optional.of(readOnly));

        OciContainerRegistryService service = new OciContainerRegistryService(
                repo, t -> mock(SimpleAuthenticationDetailsProvider.class), p -> client);

        assertThrows(OciPermissionDeniedException.class,
                () -> service.createRepository(12L, "app/test", false, false, null));
        assertThrows(OciPermissionDeniedException.class,
                () -> service.deleteRepository(12L, "repo-1"));
        assertThrows(OciPermissionDeniedException.class,
                () -> service.deleteImage(12L, "img-1"));

        Tenant full = sampleTenant(13L, "us-phoenix-1", null, null);
        when(repo.findById(13L)).thenReturn(Optional.of(full));
        service.deleteRepository(13L, "repo-1");
        service.deleteImage(13L, "img-1");
        verify(client).deleteContainerRepository(any(DeleteContainerRepositoryRequest.class));
        verify(client).deleteContainerImage(any(DeleteContainerImageRequest.class));
    }

    private static Tenant sampleTenant(Long id, String region, String mode, String permissionsJson) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setTenancy("ocid1.tenancy.oc1..example");
        tenant.setTenantId("ocid1.user.oc1..example");
        tenant.setRegion(region);
        tenant.setPermissionMode(mode);
        tenant.setPermissionsJson(permissionsJson);
        return tenant;
    }
}
