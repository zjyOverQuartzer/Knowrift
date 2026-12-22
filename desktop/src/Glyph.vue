<script setup lang="ts">
const icons = {
  close: 'm6 6 12 12M18 6 6 18',
  graph: 'M9 12h6m-4-2 4-4m-4 8 4 4M9 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0ZM21 5a3 3 0 1 1-6 0 3 3 0 1 1 6 0ZM21 19a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z',
  home: 'M3 10 12 3l9 7v10H15v-7H9v7H3z',
  plus: 'M12 5v14M5 12h14',
  folder: 'M3 7V5a1 1 0 0 1 1-1h6l3 3h7a1 1 0 0 1 1 1v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7Zm0 3h18',
  settings: 'M4 7h9m4 0h3M4 17h3m4 0h9M17 7a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0ZM12 17a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0Z',
  book: 'M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14',
  grid: 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z',
  list: 'M4 6h1m4 0h11M4 12h1m4 0h11M4 18h1m4 0h11',
  arrow: 'm9 6 6 6-6 6',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0zm-2 5 6 6',
  side: 'M4 4h16a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1ZM9 4v16',
  history: 'M3 10a9 9 0 1 1 2 8M3 5v5h5m4-3v5l3 2',
  file: 'M5 3h9l5 5v13H5zM14 3v6h5m-10 4h6m-6 4h4',
  upload: 'M4 15v5h16v-5M12 4v11M7 9l5-5 5 5',
  refresh: 'M4 10a8 8 0 1 1 1 7M4 5v5h5',
  play: 'M6 4l13 8-13 8z',
  bulb: 'M9 17c0-4-4-4-4-9a7 7 0 0 1 14 0c0 5-4 5-4 9zM10 21h4'
  ,moon: 'M20 15.5A8.5 8.5 0 0 1 8.5 4 8.5 8.5 0 1 0 20 15.5Z'
}
defineProps<{ name: keyof typeof icons }>()
</script>
<template>
  <svg class="glyph" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="icons[name]" /></svg>
</template>
