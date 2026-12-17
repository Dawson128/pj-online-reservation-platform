import { computed, ref, watch } from 'vue'
import { hasAction } from '../../app/session'
import { path, useRead } from '../../shared/ui/requests'
import type { StatisticBasis, StatisticBasisSlice } from './model'
import { sourceNames } from './trace'

export function sliceLabel(slice: StatisticBasisSlice) {
  return slice.sourceType === null ? (slice.open ? '座位开放' : '座位未开放 / 停用')
    : (sourceNames[slice.sourceType] || slice.sourceType) + (slice.active ? ' · 有效作用片段' : ' · 无效片段，不计入')
}

export function useStatisticBasis(target: () => { roomId: string; date: string }) {
  const reader = useRead<StatisticBasis>()
  const open = ref(false), page = ref(1)
  const permitted = computed(() => hasAction('statistics:read'))
  function reset() { open.value = false; page.value = 1; reader.clear() }
  watch(() => [target().roomId, target().date, permitted.value], reset, { flush: 'sync' })
  async function load(nextPage = 1) {
    if (!permitted.value) { reset(); return }
    page.value = nextPage
    // Each response is a complete summary plus one page at a new snapshot. Never append pages.
    return reader.load(path('statistics/basis', { ...target(), page: nextPage }))
  }
  function toggle() {
    if (open.value) reset()
    else if (permitted.value) { open.value = true; void load() }
  }
  return { ...reader, open, page, permitted, load, toggle }
}
