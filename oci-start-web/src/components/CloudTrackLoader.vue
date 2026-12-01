<script setup lang="ts">
import { computed, useId } from 'vue'

const props = withDefaults(defineProps<{
  size?: 'sm' | 'md' | 'lg'
  label?: string
}>(), {
  size: 'lg',
  label: 'Loading',
})

const uid = useId()
const primaryGradId = computed(() => `cloud-track-primary-${uid}`)

// Precision flat-top rounded-hexagon runway (100% original OCI-START geometry)
const OUTER_TRACK_PATH =
  'M 48 13.9 L 72 13.9 Q 82 13.9 87 22.56 L 99 43.34 Q 104 52 99 60.66 L 87 81.44 Q 82 90.1 72 90.1 L 48 90.1 Q 38 90.1 33 81.44 L 21 60.66 Q 16 52 21 43.34 L 33 22.56 Q 38 13.9 48 13.9 Z'

// Subtle inner concentric lane guide
const INNER_GUIDE_PATH =
  'M 50.5 22.56 L 69.5 22.56 Q 77 22.56 80.75 29.06 L 90.25 45.5 Q 94 52 90.25 58.5 L 80.75 74.94 Q 77 81.44 69.5 81.44 L 50.5 81.44 Q 43 81.44 39.25 74.94 L 29.75 58.5 Q 26 52 29.75 45.5 L 39.25 29.06 Q 43 22.56 50.5 22.56 Z'
</script>

<template>
  <div class="cloud-track-loader" :class="`is-${props.size}`">
    <progress class="cloud-track-semantic" :aria-label="props.label" />
    <svg
      class="cloud-track-svg"
      viewBox="0 0 120 104"
      fill="none"
      aria-hidden="true"
      focusable="false"
    >
      <defs>
        <linearGradient :id="primaryGradId" x1="16" y1="14" x2="104" y2="90" gradientUnits="userSpaceOnUse">
          <stop offset="0%" class="track-grad-start" />
          <stop offset="55%" class="track-grad-mid" />
          <stop offset="100%" class="track-grad-end" />
        </linearGradient>
      </defs>

      <!-- Subtle inner architectural lane -->
      <path
        class="track-inner-guide"
        :d="INNER_GUIDE_PATH"
        stroke-width="1"
        stroke-dasharray="2.5 3.5"
      />

      <!-- Recessed runway base rail -->
      <path
        class="track-rail"
        :d="OUTER_TRACK_PATH"
        stroke-width="6.5"
        stroke-linejoin="round"
      />

      <!-- Soft optical glow following the primary ribbon -->
      <path
        class="track-runner-glow"
        :d="OUTER_TRACK_PATH"
        pathLength="100"
        :stroke="`url(#${primaryGradId})`"
        stroke-width="10.5"
        stroke-linecap="round"
      />

      <!-- Primary pine-teal luminous runner -->
      <path
        class="track-runner-primary"
        :d="OUTER_TRACK_PATH"
        pathLength="100"
        :stroke="`url(#${primaryGradId})`"
        stroke-width="6.5"
        stroke-linecap="round"
      />

      <!-- Counter-orbiting warm terracotta accent runner -->
      <path
        class="track-runner-accent"
        :d="OUTER_TRACK_PATH"
        pathLength="100"
        stroke-width="6.5"
        stroke-linecap="round"
      />

      <!-- OCI-START center isometric cube emblem -->
      <g class="track-core" transform="translate(46, 38) scale(1.1667)">
        <path
          class="track-core-outline"
          d="M12 2.75L20 7.35v9.3L12 21.25 4 16.65v-9.3L12 2.75z"
          stroke-width="1.5"
          stroke-linejoin="round"
        />
        <path
          class="track-core-ribs"
          d="M12 12l8-4.65M12 12v9.25M12 12L4 7.35"
          stroke-width="1.35"
          stroke-linejoin="round"
        />
        <circle class="track-core-dot" cx="12" cy="12" r="2.2" />
      </g>
    </svg>
  </div>
</template>

<style scoped>
.cloud-track-loader {
  --_track-duration: 1.85s;
  --_track-rail: #e3dfd8;
  --_track-guide: rgba(49, 45, 42, 0.22);
  --_track-primary-start: #005b7a;
  --_track-primary-mid: #00789f;
  --_track-primary-end: #2ba5c9;
  --_track-accent: #c74634;
  --_track-core-ink: rgba(49, 45, 42, 0.56);
  --_track-core-ribs: rgba(49, 45, 42, 0.28);

  position: relative;
  display: inline-grid;
  place-items: center;
  width: 108px;
  height: 94px;
  user-select: none;
}

.cloud-track-loader.is-md {
  width: 84px;
  height: 73px;
}

.cloud-track-loader.is-sm {
  width: 60px;
  height: 52px;
}

:global([data-theme="dark"]) .cloud-track-loader {
  --_track-rail: #2f2b27;
  --_track-guide: rgba(245, 243, 239, 0.16);
  --_track-primary-start: #2689ab;
  --_track-primary-mid: #4db8d9;
  --_track-primary-end: #8be0f7;
  --_track-accent: #e06b57;
  --_track-core-ink: rgba(245, 243, 239, 0.52);
  --_track-core-ribs: rgba(245, 243, 239, 0.24);
}

.cloud-track-semantic {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
  border: 0;
}

.cloud-track-svg {
  width: 100%;
  height: 100%;
  display: block;
  overflow: visible;
}

.track-grad-start {
  stop-color: var(--_track-primary-start);
}

.track-grad-mid {
  stop-color: var(--_track-primary-mid);
}

.track-grad-end {
  stop-color: var(--_track-primary-end);
}

.track-inner-guide {
  stroke: var(--_track-guide);
}

.track-rail {
  stroke: var(--_track-rail);
}

.track-runner-glow {
  display: none;
  opacity: 0.2;
  filter: blur(4.5px);
  stroke-dasharray: 26 74;
  stroke-dashoffset: 0;
}

.track-runner-primary {
  stroke-dasharray: 26 74;
  stroke-dashoffset: 0;
  animation:
    cloud-track-orbit var(--_track-duration) linear infinite,
    cloud-track-breathe-primary var(--_track-duration) ease-in-out infinite;
}

.track-runner-accent {
  stroke: var(--_track-accent);
  stroke-dasharray: 10 90;
  stroke-dashoffset: -50;
  animation:
    cloud-track-orbit-counter var(--_track-duration) linear infinite,
    cloud-track-breathe-accent var(--_track-duration) ease-in-out infinite;
}

.track-core-outline {
  stroke: var(--_track-core-ink);
}

.track-core-ribs {
  stroke: var(--_track-core-ribs);
}

.track-core-dot {
  fill: var(--_track-accent);
  transform-box: fill-box;
  transform-origin: center;
}

@media (prefers-reduced-motion: no-preference) {
  .track-runner-glow {
    display: inline;
    animation:
      cloud-track-orbit var(--_track-duration) linear infinite,
      cloud-track-breathe-primary var(--_track-duration) ease-in-out infinite;
  }

  .track-core-dot {
    animation: cloud-track-core-breath 2.4s ease-in-out infinite;
  }
}

@media (prefers-reduced-motion: reduce) {
  .cloud-track-loader {
    --_track-duration: 8s;
  }

  .track-runner-primary {
    animation: cloud-track-orbit var(--_track-duration) linear infinite;
  }

  .track-runner-accent {
    animation: cloud-track-orbit-counter var(--_track-duration) linear infinite;
  }
}

@media (forced-colors: active) {
  .cloud-track-loader {
    forced-color-adjust: none;
    --_track-rail: Canvas;
    --_track-guide: GrayText;
    --_track-primary-start: Highlight;
    --_track-primary-mid: Highlight;
    --_track-primary-end: Highlight;
    --_track-accent: CanvasText;
    --_track-core-ink: CanvasText;
    --_track-core-ribs: GrayText;
  }

  .track-rail {
    stroke: GrayText;
    opacity: 0.45;
  }

  .track-runner-glow {
    display: none;
  }
}

@keyframes cloud-track-orbit {
  from {
    stroke-dashoffset: 0;
  }
  to {
    stroke-dashoffset: -100;
  }
}

@keyframes cloud-track-orbit-counter {
  from {
    stroke-dashoffset: -50;
  }
  to {
    stroke-dashoffset: -150;
  }
}

@keyframes cloud-track-breathe-primary {
  0%,
  100% {
    stroke-dasharray: 24 76;
  }
  50% {
    stroke-dasharray: 36 64;
  }
}

@keyframes cloud-track-breathe-accent {
  0%,
  100% {
    stroke-dasharray: 9 91;
  }
  50% {
    stroke-dasharray: 14 86;
  }
}

@keyframes cloud-track-core-breath {
  0%,
  100% {
    opacity: 0.72;
    transform: scale(0.92);
  }
  50% {
    opacity: 1;
    transform: scale(1.06);
  }
}
</style>
