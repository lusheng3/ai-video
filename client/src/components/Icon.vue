<script setup>
defineProps({ name: String, size: { type: Number, default: 18 } })
const paths = {
  user: 'M19 21v-1a6 6 0 0 0-6-6h-2a6 6 0 0 0-6 6v1 M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  lock: 'M6 10H18Q20 10 20 12V19Q20 21 18 21H6Q4 21 4 19V12Q4 10 6 10Z M7 10V7a5 5 0 1 1 10 0v3 M12 14v3',
  eye: 'M2 12Q12-4 22 12Q12 28 2 12Z M15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
  hide: 'M2 2l20 20 M9 5Q16 3 22 12l-3 4 M15 19Q8 21 2 12l3-4 M10 10a3 3 0 0 0 4 4',
  arrow: 'M4 12h16m-6-6 6 6-6 6',
  back: 'M20 12H4l6-6m-6 6 6 6',
  chevron: 'm9 6 6 6-6 6',
  down: 'm6 9 6 6 6-6',
  play: 'M8 5 19 12 8 19Z',
  help: 'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0 M9 9a3 3 0 1 1 5 2.3q-2 1-2 2.7 M12 17h.01',
  check: 'm5 12 4 4 10-10',
  close: 'm6 6 12 12m0-12L6 18',
  add: 'M12 4v16M4 12h16',
  upload: 'M12 16V3m-5 5 5-5 5 5M4 15v4q0 2 2 2h12q2 0 2-2v-4',
  search: 'M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0M16 16l5 5',
  video: 'M5 5h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2Zm12 5 5-3v10l-5-3',
  clock: 'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0 M12 6v6l4 2',
  refresh: 'M20 11a8 8 0 1 0-2 7 M20 5v6h-6',
  copy: 'M10 9h9a2 2 0 0 1 2 2v9a1 1 0 0 1-1 1H10q-2 0-2-2v-8q0-2 2-2 Z M4 16H3V5q0-2 2-2h10v2',
  book: 'M3 5q4-2 9 1 5-3 9-1v14q-4-2-9 1-5-3-9-1ZM12 6v14',
  list: 'M8 5h13M8 12h13M8 19h13M3 5h.2M3 12h.2M3 19h.2',
  spark: 'M10 4q1 8 8 9-7 1-8 9-1-8-8-9 7-1 8-9Z M19 2v6m-3-3h6',
  exit: 'M10 3H5Q3 3 3 5V19Q3 21 5 21H10 M10 12h11m-5-5 5 5-5 5',
  shield: 'M12 2 4 5v6q0 7 8 11 8-4 8-11V5ZM8 12l3 3 5-6',
  save: 'M12 3v12m5-5-5 5-5-5 M4 16v4h16v-4',
  edit: 'M3 21l5-1L21 7l-4-4L4 16Zm11-15 4 4'
}
</script>
<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 24 24"
    :fill="name === 'play' ? 'currentColor' : 'none'"
    stroke="currentColor"
    stroke-width="1.75"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <path :d="paths[name]" />
  </svg>
</template>
