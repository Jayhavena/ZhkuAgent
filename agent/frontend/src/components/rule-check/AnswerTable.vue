<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue'

defineProps({ block: { type: Object, required: true } })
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
            <th v-for="(title, col) in block.headers" :key="col" scope="col" :style="{ textAlign: block.align[col] }">{{ title }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="(cells, row) in block.rows" :key="row">
              <td v-for="(value, col) in cells" :key="col" :style="{ textAlign: block.align[col] }">{{ value }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>
