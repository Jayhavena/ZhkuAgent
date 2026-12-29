<script setup>
import { computed, h } from 'vue'
import AnswerTable from './AnswerTable.vue'
import { answerBlocks } from './answer-blocks.js'

const props = defineProps({ text: { type: String, required: true } })
const blocks = computed(() => answerBlocks(props.text))
// 固定节点白名单，所有字符串仍走 Vue 的文本转义。数字和表格单元格不做格式化。
const InlineText = ({ value }) => value.split(/\*\*([^*\n]+)\*\*/g)
  .map((part, index) => index % 2 ? h('strong', part) : part)
</script>

<template>
  <template v-if="blocks[0].kind === 'plain'">{{ text }}<slot /></template>
  <template v-else-if="blocks.length === 1 && blocks[0].kind === 'paragraph'"><InlineText :value="text" /><slot /></template>
  <div v-else class="answer-blocks">
    <template v-for="(block, index) in blocks" :key="index">
      <h4 v-if="block.kind === 'heading'"><InlineText :value="block.text" /></h4>
      <component v-else-if="block.entries" :is="block.kind === 'ol' ? 'ol' : 'ul'">
        <li v-for="(entry, row) in block.entries" :key="row"><InlineText :value="entry" /></li>
      </component>
      <AnswerTable v-else-if="block.kind === 'table'" :block="block" />
      <details v-else-if="block.kind === 'address'" class="unverified-address">
        <summary><bdi>{{ block.host }}</bdi> · 网址未核实</summary>
        <bdi dir="ltr" class="unverified-address-url">{{ block.text }}</bdi>
      </details>
      <p v-else><InlineText :value="block.text" /></p>
    </template>
    <!-- 多块共享同一 claim，不能把整条引用变成最后一个步骤或单元格的依据。 -->
    <div v-if="$slots.default" class="block-references">本条依据<slot /></div>
  </div>
</template>
