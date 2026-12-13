<template>
  <DeviceOperationShell active-tab="shadow">
    <template #default="{ deviceId, isCurrent }">
      <ShadowPanel :device-id="deviceId" :is-current="isCurrent" />
    </template>
  </DeviceOperationShell>
</template>

<script setup lang="ts">
import DeviceOperationShell from "@/features/device/components/DeviceOperationShell.vue";
import ShadowPanel from "@/features/shadow/components/ShadowPanel.vue";
</script>
