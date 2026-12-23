<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import {
  ARCHITECTURE_LAYERS,
  ENGINEERING_GUARDRAILS,
  RESUME_HIGHLIGHTS,
  SHOWCASE_META,
  STATE_MACHINES,
} from '../showcase/showcaseData.js';

const props = defineProps({
  open: { type: Boolean, default: false },
});

const emit = defineEmits(['close', 'jump']);

const activeTab = ref('arch'); // 'arch' | 'fsm' | 'resume' | 'guardrails'
const selectedNodeId = ref('grounded-reply');
const activeMachineKey = ref('seckill'); // 'seckill' | 'agent'

const allNodes = computed(() => ARCHITECTURE_LAYERS.flatMap((layer) => layer.nodes));

const selectedNode = computed(
  () => allNodes.value.find((n) => n.id === selectedNodeId.value) || allNodes.value[0]
);

const currentMachine = computed(() => STATE_MACHINES[activeMachineKey.value]);

function handleKeydown(e) {
  if (e.key === 'Escape' && props.open) {
    emit('close');
  }
}

function handleJump(target) {
  emit('jump', target);
  emit('close');
}

onMounted(() => {
  window.addEventListener('keydown', handleKeydown);
});

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown);
});
</script>

<template>
  <div v-if="open" class="arch-backdrop" role="dialog" aria-modal="true" @click.self="emit('close')">
    <div class="arch-modal">
      <header class="arch-header">
        <div>
          <div class="arch-title-row">
            <h2>{{ SHOWCASE_META.projectName }} · 系统架构与工程实证导览</h2>
            <span class="arch-author-tag">简历项目同步站 · {{ SHOWCASE_META.author }}</span>
          </div>
          <p class="arch-subtitle">{{ SHOWCASE_META.subtitle }}</p>
        </div>
        <button type="button" class="arch-close" aria-label="关闭导览弹窗" @click="emit('close')">
          ×
        </button>
      </header>

      <nav class="arch-tabs" role="tablist">
        <button
          type="button"
          class="arch-tab"
          :class="{ active: activeTab === 'arch' }"
          @click="activeTab = 'arch'"
        >
          交互式架构全景
        </button>
        <button
          type="button"
          class="arch-tab"
          :class="{ active: activeTab === 'fsm' }"
          @click="activeTab = 'fsm'"
        >
          双核心状态机
        </button>
        <button
          type="button"
          class="arch-tab"
          :class="{ active: activeTab === 'resume' }"
          @click="activeTab = 'resume'"
        >
          简历亮点 1:1 实证
        </button>
        <button
          type="button"
          class="arch-tab"
          :class="{ active: activeTab === 'guardrails' }"
          @click="activeTab = 'guardrails'"
        >
          工程红线与护栏
        </button>
      </nav>

      <div class="arch-body">
        <!-- Tab 1: 交互式架构全景 -->
        <div v-if="activeTab === 'arch'" class="arch-split">
          <div class="arch-diagram">
            <p class="diagram-tip">点击任意架构模块，右侧查看真实源码路径、设计边界并跳转实测：</p>
            <div v-for="layer in ARCHITECTURE_LAYERS" :key="layer.id" class="arch-layer">
              <div class="layer-title">{{ layer.label }}</div>
              <div class="layer-nodes">
                <button
                  v-for="node in layer.nodes"
                  :key="node.id"
                  type="button"
                  class="arch-node-btn"
                  :class="{ active: selectedNodeId === node.id }"
                  @click="selectedNodeId = node.id"
                >
                  <span class="node-badge">{{ node.badge }}</span>
                  <strong>{{ node.title }}</strong>
                  <span class="node-metric">{{ node.metrics }}</span>
                </button>
              </div>
            </div>
          </div>

          <aside v-if="selectedNode" class="arch-detail-card">
            <div class="detail-badge-row">
              <span class="node-badge solid">{{ selectedNode.badge }}</span>
              <code class="mono code-path">{{ selectedNode.sourcePath }}</code>
            </div>
            <h3>{{ selectedNode.title }}</h3>
            <p class="detail-summary">{{ selectedNode.summary }}</p>

            <div class="detail-box">
              <h4>工程实现与护栏边界</h4>
              <ul class="boundary-list">
                <li v-for="(item, idx) in selectedNode.boundaries" :key="idx">{{ item }}</li>
              </ul>
            </div>

            <div class="detail-metric-bar">
              <span>可核对实测结果</span>
              <strong>{{ selectedNode.metrics }}</strong>
            </div>

            <button
              v-if="selectedNode.jumpTarget"
              type="button"
              class="btn-primary full"
              @click="handleJump(selectedNode.jumpTarget)"
            >
              {{ selectedNode.jumpTarget.ctaLabel }}
            </button>
          </aside>
        </div>

        <!-- Tab 2: 双核心状态机 -->
        <div v-else-if="activeTab === 'fsm'" class="fsm-pane">
          <div class="fsm-switch">
            <button
              type="button"
              class="fsm-toggle"
              :class="{ active: activeMachineKey === 'seckill' }"
              @click="activeMachineKey = 'seckill'"
            >
              秒杀 Outbox · RabbitMQ · Savepoint 状态机
            </button>
            <button
              type="button"
              class="fsm-toggle"
              :class="{ active: activeMachineKey === 'agent' }"
              @click="activeMachineKey = 'agent'"
            >
              AgentLoop 受控推理 · GroundedReply 核验状态机
            </button>
          </div>

          <div class="fsm-head">
            <h3>{{ currentMachine.title }}</h3>
            <p class="muted">{{ currentMachine.subtitle }}</p>
          </div>

          <ol class="fsm-steps">
            <li v-for="s in currentMachine.happyPath" :key="s.step" class="fsm-step-card">
              <div class="fsm-step-top">
                <span class="fsm-num">{{ s.step }}</span>
                <strong>{{ s.name }}</strong>
              </div>
              <code class="mono fsm-code">{{ s.code }}</code>
              <p>{{ s.detail }}</p>
            </li>
          </ol>

          <h4 class="fsm-subhead">异常分支、降级与故障自愈裁决</h4>
          <div class="fsm-branches">
            <article v-for="b in currentMachine.branches" :key="b.state" class="branch-card">
              <div class="branch-state mono">{{ b.state }}</div>
              <p class="branch-trigger"><strong>触发条件：</strong>{{ b.trigger }}</p>
              <p class="branch-action"><strong>确定性裁决：</strong>{{ b.action }}</p>
            </article>
          </div>
        </div>

        <!-- Tab 3: 简历亮点同步 -->
        <div v-else-if="activeTab === 'resume'" class="resume-grid">
          <article v-for="item in RESUME_HIGHLIGHTS" :key="item.id" class="resume-card">
            <div class="resume-card-head">
              <div>
                <span class="resume-tag">{{ item.tag }}</span>
                <h3>{{ item.title }}</h3>
              </div>
              <button
                type="button"
                class="btn-secondary"
                @click="
                  handleJump({
                    view: item.jumpView,
                    scenarioId: item.jumpScenario,
                    xrayTab: item.jumpXrayTab,
                  })
                "
              >
                {{ item.jumpLabel }}
              </button>
            </div>
            <div class="resume-cols">
              <div class="resume-col">
                <span class="col-label">业务与底层痛点</span>
                <p>{{ item.painPoint }}</p>
              </div>
              <div class="resume-col">
                <span class="col-label">架构与代码方案</span>
                <p>{{ item.solution }}</p>
              </div>
              <div class="resume-col verified">
                <span class="col-label">量化实测验证</span>
                <p>{{ item.verification }}</p>
              </div>
            </div>
          </article>
        </div>

        <!-- Tab 4: 工程红线与护栏 -->
        <div v-else class="guardrails-pane">
          <div class="guardrail-grid">
            <article v-for="g in ENGINEERING_GUARDRAILS" :key="g.title" class="guardrail-card">
              <h3>{{ g.title }}</h3>
              <p>{{ g.rule }}</p>
              <code class="mono code-path">源码核查：{{ g.codeRef }}</code>
            </article>
          </div>

          <div class="stack-banner">
            <span class="stack-label">项目真实技术栈：</span>
            <div class="stack-chips">
              <span v-for="tech in SHOWCASE_META.stack" :key="tech" class="stack-chip">
                {{ tech }}
              </span>
            </div>
          </div>
        </div>
      </div>

      <footer class="arch-footer">
        <span class="muted">提示：关闭导览后可直接体验流式对话、秒杀故障注入模拟与 MySQL 行锁剖析台。</span>
        <div class="arch-footer-btns">
          <button
            type="button"
            class="btn-secondary"
            @click="handleJump({ view: 'xray', xrayTab: 'benchmark' })"
          >
            直达 3,600 单压测与锁剖析
          </button>
          <button type="button" class="btn-primary" @click="emit('close')">
            进入交互工作台
          </button>
        </div>
      </footer>
    </div>
  </div>
</template>
