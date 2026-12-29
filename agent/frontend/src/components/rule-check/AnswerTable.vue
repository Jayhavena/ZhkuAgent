<script setup>
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'

const props = defineProps({ block: { type: Object, required: true } })
const NUMERIC_CELL_RE = /^[+-]?\d+(?:\.\d+)?%?$/
// 仅按单元格字面格式判定纯数字列居中呈现，表头与对应列共用同一对齐基准，不修改数值或推断列含义。
const columnAligns = computed(() => props.block.headers.map((_, col) => {
  const values = props.block.rows.map(row => String(row[col] ?? '').trim()).filter(Boolean)
  return values.length > 0 && values.every(v => NUMERIC_CELL_RE.test(v)) ? 'center' : props.block.align[col]
}))
const viewport = ref(null)
const overflow = ref(false)
const canScrollLeft = ref(false)
const canScrollRight = ref(false)
let observer

function updateScrollState() {
  const box = viewport.value
  if (!box) return
  const hasOverflow = box.scrollWidth > box.clientWidth + 1
  overflow.value = hasOverflow
  canScrollLeft.value = hasOverflow && box.scrollLeft > 2
  canScrollRight.value = hasOverflow && box.scrollLeft + box.clientWidth < box.scrollWidth - 2
}

onMounted(() => {
  const box = viewport.value
  if (!box) return
  updateScrollState()
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(updateScrollState)
    observer.observe(box)
    const table = box.querySelector('table')
    if (table) observer.observe(table)
  }
})
onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <div class="answer-table-wrap">
    <p v-if="overflow" class="table-guide">左右滑动查看完整表格</p>
    <div
      class="answer-table-frame"
      :data-scroll-left="canScrollLeft || undefined"
      :data-scroll-right="canScrollRight || undefined"
    >
      <div
        ref="viewport"
        class="answer-table"
        :tabindex="overflow ? 0 : undefined"
        role="region"
        :aria-label="overflow ? '数据表，可用左右方向键滚动' : '数据表'"
        @scroll.passive="updateScrollState"
      >
        <table>
          <thead><tr>
            <th v-for="(title, col) in block.headers" :key="col" scope="col" :style="{ textAlign: columnAligns[col] }">{{ title }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="(cells, row) in block.rows" :key="row">
              <td v-for="(value, col) in cells" :key="col" :style="{ textAlign: columnAligns[col] }">{{ value }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>
