<script>
import { h, ref } from 'vue'
import { cva } from 'class-variance-authority'
import { cn } from '../../lib/cn.js'

// Preflight 关闭时原生按钮自带边框，每个变体都要声明边框宽度和样式。
const button = cva('inline-flex shrink-0 items-center justify-center gap-1.5 whitespace-nowrap rounded-za-sm font-medium transition-[background-color,border-color,color,transform] duration-za-fast ease-za enabled:active:scale-[0.97] disabled:cursor-not-allowed disabled:opacity-[.56]', {
  variants: {
    variant: {
      primary: 'border border-solid border-accent bg-accent text-ink-inverse font-semibold enabled:hover:bg-accent-hover',
      secondary: 'border border-solid border-default bg-surface text-accent hover:bg-hover hover:border-strong disabled:hover:bg-surface disabled:hover:border-default',
      ghost: 'border-0 bg-transparent text-accent hover:bg-hover disabled:hover:bg-transparent',
      danger: 'border border-solid border-status-danger-border bg-surface text-status-danger-fg enabled:hover:bg-status-danger-bg',
      link: 'border-0 bg-transparent text-accent underline underline-offset-4 hover:text-accent-hover',
    },
    size: {
      sm: 'h-[34px] px-2.5 text-[13px]',
      md: 'h-[42px] px-4 text-[14px]',
      icon: 'h-[42px] w-[42px] p-0 text-[14px]',
      'icon-sm': 'h-[34px] w-[34px] p-0 text-[13px]',
    },
  },
})

export default {
  inheritAttrs: false,
  props: {
    as: { type: String, default: 'button', validator: value => ['button', 'a'].includes(value) },
    type: { type: String, default: 'button' },
    variant: { type: String, default: 'primary' },
    size: { type: String, default: 'md' },
    label: { type: String, default: '' },
  },
  setup(props, { attrs, slots, expose }) {
    const element = ref(null)
    expose({ element })
    return () => {
      const { as, type, variant, size, label } = props
      const children = slots.default ? [...slots.default(), label] : label
      return h(as, {
        ...attrs,
        class: cn(button({ variant, size }), 'leading-tight', attrs.class),
        ref: element,
        type: as === 'button' ? type : undefined,
      }, children)
    }
  },
}
</script>
