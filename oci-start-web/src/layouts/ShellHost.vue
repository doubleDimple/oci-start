<script setup lang="ts">
import { defineAsyncComponent, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import DefaultLayout from './DefaultLayout.vue'
import { isRedwoodSkin } from '@/composables/useUiSkin'

const OciRedwoodShell = defineAsyncComponent(
  () => import('@/skins/oci-redwood/OciRedwoodShell.vue'),
)

const route = useRoute()
const router = useRouter()

watch(isRedwoodSkin, active => {
  if (active) return
  if (route.path.startsWith('/redwood/tenant/')) {
    const id = String(route.params.id || '')
    void router.replace(id ? { path: '/tenants/regionList', query: { tenantId: id, cloudType: '1' } } : { path: '/tenants/list' })
  } else if (route.path.startsWith('/redwood/billing/')) {
    const id = typeof route.query.tenantId === 'string' ? route.query.tenantId : ''
    void router.replace(id ? { path: '/cost/costPage', query: { tenantId: id, cloudType: '1' } } : { path: '/tenants/list' })
  } else if (route.path.startsWith('/redwood/announcements') || route.path.startsWith('/redwood/network')) {
    const id = typeof route.query.tenantId === 'string' ? route.query.tenantId : ''
    void router.replace(id ? { path: '/tenants/regionList', query: { tenantId: id, cloudType: '1' } } : { path: '/tenants/list' })
  } else if (route.path.startsWith('/redwood/instance/')) {
    void router.replace({ path: '/oci/list' })
  }
})
</script>

<template>
  <OciRedwoodShell v-if="isRedwoodSkin" />
  <DefaultLayout v-else />
</template>
