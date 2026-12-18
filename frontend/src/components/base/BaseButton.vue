<script setup lang="ts">
withDefaults(
  defineProps<{
    variant?: 'primary' | 'secondary' | 'danger' | 'link'
    type?: 'button' | 'submit'
    disabled?: boolean
    loading?: boolean
    block?: boolean
  }>(),
  { variant: 'primary', type: 'button', disabled: false, loading: false, block: false },
)
</script>

<template>
  <button
    :type="type"
    class="base-button"
    :class="[`base-button--${variant}`, { 'base-button--block': block }]"
    :disabled="disabled || loading"
    :aria-busy="loading ? 'true' : undefined"
  >
    <slot />
  </button>
</template>

<style scoped>
.base-button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-2);
  min-height: var(--touch-min);
  padding: 12px 19px;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  font-weight: var(--fw-semibold);
  white-space: nowrap;
  cursor: pointer;
  background: none;
}

.base-button:disabled {
  cursor: not-allowed;
  background: #e4e9ef;
  border-color: #e4e9ef;
  color: #5e6b7a;
}

.base-button--primary {
  background: var(--c-brand);
  color: #fff;
}

.base-button--secondary {
  border-color: var(--c-input);
  background: #fff;
  color: var(--c-body);
}

.base-button--danger {
  border-color: #d7a6a6;
  background: #fff;
  color: var(--c-danger);
}

.base-button--link {
  min-height: var(--touch-min);
  padding: 0 4px;
  color: var(--c-link);
  font-size: var(--fs-sm);
}

.base-button--block {
  width: 100%;
}
</style>
