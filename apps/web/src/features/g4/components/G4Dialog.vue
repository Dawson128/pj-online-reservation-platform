<script setup lang="ts">
import { useId, ref, watch } from 'vue';

/**
 * 原生 `<dialog>` 的薄封装。
 *
 * <p>用原生元素而不是自己拼遮罩，是为了拿到浏览器自带的焦点陷阱与 Escape 语义；
 * 这里只补两件事：`open` 变化时同步 showModal/close，以及把取消事件交回父组件决定
 * （是否允许关闭要由"正在提交"这类业务状态说了算）。
 */
const props = defineProps<{ open: boolean; title: string; description?: string }>();
const emit = defineEmits<{ close: [] }>();
const element = ref<HTMLDialogElement | null>(null);
const titleId = useId();

watch(
  () => props.open,
  open => {
    const dialog = element.value;
    if (!dialog) return;
    if (open && !dialog.open) dialog.showModal();
    if (!open && dialog.open) dialog.close();
  },
  { flush: 'post' },
);

function onCancel(event: Event): void {
  event.preventDefault();
  emit('close');
}
</script>

<template>
  <dialog ref="element" class="g4-dialog" :aria-labelledby="titleId" @cancel="onCancel">
    <header class="g4-dialog-heading">
      <div>
        <h2 :id="titleId">{{ title }}</h2>
        <p v-if="description">{{ description }}</p>
      </div>
      <button class="g4-dialog-close" type="button" aria-label="关闭" @click="emit('close')">×</button>
    </header>
    <div class="g4-dialog-body">
      <slot />
    </div>
  </dialog>
</template>
