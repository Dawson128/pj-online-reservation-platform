<script setup lang="ts">
import { computed } from 'vue';
import { exceptionText, openingSummary, weeklyGroups } from '../api';
import type { Opening } from '../api';

/**
 * 开放规则的只读展示。
 *
 * <p>空周规则不是"全天开放"——领域层 {@code OpeningCalendar.neverOpen()}
 * 就是这个形状，页面必须说清"从不开放"，否则管理员会以为房间随时可用。
 */
const props = defineProps<{ opening: Opening }>();
const groups = computed(() => weeklyGroups(props.opening));
</script>

<template>
  <div class="g4-opening">
    <p class="g4-caption">{{ openingSummary(opening) }}（规则版本 {{ opening.version }}）</p>
    <ul v-if="groups.length" class="g4-weekly">
      <li v-for="group in groups" :key="group.period + group.days">
        <strong>{{ group.days }}</strong>
        <span>{{ group.period }}</span>
      </li>
    </ul>
    <p v-else class="g4-note">未配置周规则：该房间当前任何时段都不开放，学生无法申请。</p>
    <div v-if="opening.exceptions.length" class="g4-section">
      <h3>例外日（整体覆盖周规则）</h3>
      <ul class="g4-weekly">
        <li v-for="day in opening.exceptions" :key="day.date">
          <strong>{{ day.date }}</strong>
          <span>{{ exceptionText(day).replace(day.date + ' ', '') }}</span>
        </li>
      </ul>
    </div>
  </div>
</template>
