<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue'

defineProps({ block: { type: Object, required: true } })
const viewport = ref(null)
const overflow = ref(false)
let observer
onMounted(() => {
  const box = viewport.value
  observer = new ResizeObserver(() => { overflow.value = box.scrollWidth > box.clientWidth })
  observer.observe(box)
  observer.observe(box.querySelector('table'))
})
onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <div>
    <p v-if="overflow" class="table-guide">左右滑动查看完整表格</p>
    <div ref="viewport" class="answer-table" :tabindex="overflow ? 0 : undefined" role="region"
      :aria-label="overflow ? '数据表，可用左右方向键滚动' : '数据表'">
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
</template>
