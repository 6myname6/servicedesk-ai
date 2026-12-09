<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'

import { kbApi } from '@/api/kb'
import { formatShortDateTime } from '@/utils/format'

/**
 * 知识文章状态展示配置。
 *
 * <p>状态取值与开发文档 P-06 一致：PENDING 灰、PARSING/INDEXING 蓝、
 * READY 绿、FAILED 红（悬浮显示失败原因）。</p>
 */
const KB_STATUS = {
  PENDING: { label: '待解析', variant: 'pending', hint: '等待解析任务调度' },
  PARSING: { label: '解析中', variant: 'running', hint: '正在抽取文档文本' },
  INDEXING: { label: '索引中', variant: 'running', hint: '正在切分并写入向量库' },
  READY: { label: '已就绪', variant: 'ready', hint: '可被 AI 知识推荐检索' },
  FAILED: { label: '失败', variant: 'failed', hint: '解析或索引失败' }
}

/** 状态筛选项。 */
const STATUS_FILTERS = [
  { value: '', label: '全部状态' },
  { value: 'READY', label: '已就绪' },
  { value: 'PENDING', label: '待解析' },
  { value: 'PARSING', label: '解析中' },
  { value: 'INDEXING', label: '索引中' },
  { value: 'FAILED', label: '失败' }
]

/** 分类预置项；后端分类为自由字符串（≤32），因此下拉允许自定义输入。 */
const KB_CATEGORIES = ['设备手册', '故障案例', '操作流程', '安全规范', '软件使用', '其他']

/** 每页条数，与后端分页上限 100 一致，取常用的三档。 */
const PAGE_SIZES = [10, 20, 50]

/** 处理中状态的轮询间隔，上传/重建后用于自动刷新到终态。 */
const POLL_INTERVAL = 5000

/** 轮询次数上限，避免异常数据导致无限刷新（5 分钟）。 */
const MAX_POLL_TIMES = 60

/** 上传文档大小上限 20MB，与接口文档 6.7 一致。 */
const MAX_UPLOAD_BYTES = 20 * 1024 * 1024

const route = useRoute()
const router = useRouter()

/** 列表加载态（首次与翻页展示骨架）。 */
const loading = ref(false)
/** 当前页文章。 */
const records = ref([])
/** 满足筛选条件的总条数。 */
const total = ref(0)

/** 查询条件。 */
const query = reactive({ keyword: '', category: '', status: '', page: 1, size: 10 })

const drawerVisible = ref(false)
const saving = ref(false)

/** 编辑抽屉表单。 */
const form = reactive({ id: null, title: '', category: '', content: '', source: '' })

/** 抽屉内正在编辑的文章详情，用于展示状态与原文件。 */
const currentArticle = ref(null)

/** 上传文档弹窗。 */
const uploadDialog = reactive({ visible: false, file: null, title: '', category: '', source: '', submitting: false })
/** el-upload 实例，上传后需要清空内部文件列表才能再次选择同一文件。 */
const uploadRef = ref(null)

/** 列表展示区间文案。 */
const rangeText = computed(() => {
  if (total.value === 0) {
    return '暂无数据'
  }
  const start = (query.page - 1) * query.size + 1
  const end = Math.min(query.page * query.size, total.value)
  return `显示 ${start}-${end} 篇，共 ${total.value} 篇`
})

/** 本页统计，口径在界面上明确标注「本页」。 */
const pageStats = computed(() => {
  const stats = { ready: 0, running: 0, failed: 0 }
  records.value.forEach((item) => {
    if (item.status === 'READY') {
      stats.ready += 1
    } else if (item.status === 'PARSING' || item.status === 'INDEXING') {
      stats.running += 1
    } else if (item.status === 'FAILED') {
      stats.failed += 1
    }
  })
  return stats
})

/** 本页是否存在处理中的文章：存在时启动轮询，全部结束后停止。 */
const hasRunning = computed(() =>
  records.value.some((item) => ['PARSING', 'INDEXING'].includes(item.status))
)

/** 抽屉标题。 */
const drawerTitle = computed(() => (form.id ? '编辑知识文章' : '新建知识文章'))

/** 是否为新建。 */
const isCreating = computed(() => form.id === null)

/** 轮询定时器。 */
let pollTimer = null
/** 本轮轮询已执行次数。 */
let pollTimes = 0

/**
 * 取状态展示配置。
 *
 * @param {string} status 状态编码
 * @returns {{label: string, variant: string, hint: string}} 展示配置
 */
function statusMeta(status) {
  return KB_STATUS[status] || { label: status, variant: 'pending', hint: '' }
}

/**
 * 组装列表请求参数，空条件不传。
 *
 * @returns {object} 接口 6.1 的查询参数
 */
function buildParams() {
  const params = { page: query.page, size: query.size }
  const keyword = query.keyword.trim()
  if (keyword) {
    params.keyword = keyword
  }
  if (query.category) {
    params.category = query.category
  }
  if (query.status) {
    params.status = query.status
  }
  return params
}

/**
 * 拉取当前页文章。
 *
 * @param {boolean} [quiet] 静默刷新：轮询时不显示加载态，避免表格闪烁
 */
async function loadList(quiet = false) {
  if (!quiet) {
    loading.value = true
  }
  try {
    const data = await kbApi.page(buildParams())
    records.value = data?.records || []
    total.value = data?.total || 0
    // 删除或筛选后当前页可能越界，回退到最后一页
    const lastPage = Math.max(1, Math.ceil(total.value / query.size))
    if (records.value.length === 0 && query.page > lastPage) {
      query.page = lastPage
      await loadList(quiet)
    }
  } finally {
    loading.value = false
  }
}

/** 点击查询：回到第一页。 */
function handleSearch() {
  query.page = 1
  loadList()
}

/** 重置筛选条件。 */
function handleReset() {
  query.keyword = ''
  query.category = ''
  query.status = ''
  query.page = 1
  loadList()
}

/**
 * 页码变化。
 *
 * @param {number} page 新页码
 */
function handlePageChange(page) {
  query.page = page
  loadList()
}

/**
 * 每页条数变化，回到第一页避免越界。
 *
 * @param {number} size 新每页条数
 */
function handleSizeChange(size) {
  query.size = size
  query.page = 1
  loadList()
}

/** 启动轮询：上传、保存并索引、重建索引后等待后端异步任务推进状态。 */
function startPolling() {
  if (pollTimer) {
    return
  }
  pollTimes = 0
  pollTimer = window.setInterval(() => {
    pollTimes += 1
    if (pollTimes > MAX_POLL_TIMES) {
      stopPolling()
      return
    }
    loadList(true)
  }, POLL_INTERVAL)
}

/** 停止轮询。 */
function stopPolling() {
  if (pollTimer) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

watch(hasRunning, (running) => (running ? startPolling() : stopPolling()))
onBeforeUnmount(stopPolling)

/** 把编辑表单重置为空。 */
function resetForm() {
  form.id = null
  form.title = ''
  form.category = ''
  form.content = ''
  form.source = ''
  currentArticle.value = null
}

/**
 * 用文章详情回填表单。
 *
 * @param {object} article 文章详情
 */
function fillForm(article) {
  form.id = article.id
  form.title = article.title || ''
  form.category = article.category || ''
  form.content = article.content || ''
  form.source = article.source || ''
  currentArticle.value = article
}

/**
 * 根据路由同步抽屉：/kb 关闭，/kb/new 新建，/kb/:id 编辑。
 *
 * <p>把抽屉状态放在 URL 上，便于刷新与回退。列表接口不返回正文，
 * 编辑时再单独请求详情（接口 6.3）。</p>
 */
async function syncFromRoute() {
  if (route.name === 'kb') {
    drawerVisible.value = false
    currentArticle.value = null
    return
  }

  if (route.params.id === 'new') {
    resetForm()
    drawerVisible.value = true
    return
  }

  const id = Number(route.params.id)
  if (!Number.isInteger(id) || id <= 0) {
    router.replace('/kb')
    return
  }

  drawerVisible.value = true
  try {
    fillForm(await kbApi.detail(id))
  } catch (error) {
    drawerVisible.value = false
    router.replace('/kb')
    if (error?.code === 404) {
      ElMessage.warning('文章不存在或已被删除')
      loadList()
    }
  }
}

/** 新建文章：跳路由，由 syncFromRoute 打开抽屉。 */
function openCreate() {
  router.push('/kb/new')
}

/**
 * 打开编辑。
 *
 * @param {object} article 列表项
 */
function openEdit(article) {
  router.push(`/kb/${article.id}`)
}

/** 关闭抽屉并回到列表路由。 */
function closeDrawer() {
  router.push('/kb')
}

/**
 * 保存文章。
 *
 * @param {boolean} indexAfter 是否保存后立即提交索引（接口 6.6）
 */
async function save(indexAfter = false) {
  if (!form.title.trim()) {
    ElMessage.warning('请输入文章标题')
    return
  }
  if (!form.content.trim()) {
    ElMessage.warning('请输入文章正文')
    return
  }

  const payload = {
    title: form.title.trim(),
    content: form.content,
    category: form.category || undefined,
    source: form.source.trim() || undefined
  }

  saving.value = true
  try {
    const article = isCreating.value
      ? await kbApi.create(payload)
      : await kbApi.update(form.id, payload)

    closeDrawer()
    await loadList()

    if (indexAfter && article?.id) {
      try {
        await kbApi.rebuild(article.id)
        ElMessage.success('已保存并提交索引，完成后状态自动更新')
      } catch (error) {
        if (error?.code === 409) {
          ElMessage.warning('该文章正在索引中，请稍后再试')
        } else {
          ElMessage.error(error?.message || '索引任务提交失败')
        }
      }
      await loadList(true)
    } else {
      ElMessage.success('文章已保存，正文变更后需重建索引才会参与 AI 推荐')
    }
  } finally {
    saving.value = false
  }
}

/**
 * 重建索引。
 *
 * @param {object} article 列表项
 */
async function rebuild(article) {
  try {
    await ElMessageBox.confirm(
      `将重新解析并索引《${article.title}》，索引期间不可重复触发。确定继续吗？`,
      '重建索引',
      { confirmButtonText: '开始重建', cancelButtonText: '取消', type: 'warning' }
    )
  } catch {
    return
  }

  try {
    await kbApi.rebuild(article.id)
    article.status = 'INDEXING'
    ElMessage.success('索引任务已提交，完成后状态自动更新')
  } catch (error) {
    if (error?.code === 409) {
      ElMessage.warning('该文章正在索引中，请稍后再试')
    } else {
      ElMessage.error(error?.message || '索引任务提交失败')
    }
  }
}

/**
 * 删除文章。
 *
 * @param {object} article 列表项
 */
async function remove(article) {
  try {
    await ElMessageBox.confirm(
      `删除后该文章及其索引分块将一并移除，不再参与 AI 知识推荐。确定删除《${article.title}》吗？`,
      '删除知识文章',
      { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' }
    )
  } catch {
    return
  }

  await kbApi.remove(article.id)
  ElMessage.success('已删除')
  await loadList()
}

/**
 * 选择待上传文档：校验格式与大小后打开信息确认弹窗。
 *
 * @param {object} uploadFile el-upload 的文件对象
 */
function handleFileChange(uploadFile) {
  uploadRef.value?.clearFiles()
  const raw = uploadFile?.raw
  if (!raw) {
    return
  }
  const extension = raw.name.split('.').pop()?.toLowerCase()
  if (!['pdf', 'docx', 'md'].includes(extension)) {
    ElMessage.warning('仅支持 pdf / docx / md 文档')
    return
  }
  if (raw.size > MAX_UPLOAD_BYTES) {
    ElMessage.warning('文档不能超过 20MB')
    return
  }
  uploadDialog.file = raw
  uploadDialog.title = raw.name.replace(/\.[^.]+$/, '')
  uploadDialog.category = ''
  uploadDialog.source = ''
  uploadDialog.visible = true
}

/** 提交上传：创建文章并异步解析索引。 */
async function submitUpload() {
  if (!uploadDialog.file || uploadDialog.submitting) {
    return
  }
  uploadDialog.submitting = true
  try {
    await kbApi.upload(uploadDialog.file, {
      title: uploadDialog.title.trim() || undefined,
      category: uploadDialog.category || undefined,
      source: uploadDialog.source.trim() || undefined
    })
    uploadDialog.visible = false
    ElMessage.success('文档已上传，正在解析与索引，完成后状态自动更新')
    query.page = 1
    await loadList()
    startPolling()
  } finally {
    uploadDialog.submitting = false
  }
}

watch(() => [route.name, route.params.id], syncFromRoute, { immediate: true })
watch(() => [query.status, query.category], () => handleSearch())

// 进入页面即拉第一页；抽屉路由（/kb/new、/kb/:id）同样需要列表数据
onMounted(() => loadList())
</script>

<template>
  <div class="kb">
    <div class="kb__head">
      <div>
        <h1 class="kb__title">知识库</h1>
        <p class="kb__desc">沉淀故障处理经验，供 AI 知识推荐与坐席问答检索；正文变更后需重建索引。</p>
      </div>
      <div class="kb__actions">
        <el-upload
          ref="uploadRef"
          :auto-upload="false"
          :show-file-list="false"
          accept=".pdf,.docx,.md"
          :on-change="handleFileChange"
        >
          <el-button>
            <el-icon><Upload /></el-icon>
            上传文档
          </el-button>
        </el-upload>
        <el-button type="primary" @click="openCreate">
          <el-icon><Plus /></el-icon>
          新建文章
        </el-button>
      </div>
    </div>

    <!-- 概览：总数取服务端，状态分布为本页口径 -->
    <div class="kb__stats">
      <div class="kb-stat">
        <span class="kb-stat__label">文章总数</span>
        <strong>{{ total }}</strong>
      </div>
      <div class="kb-stat">
        <span class="kb-stat__label">本页已就绪</span>
        <strong class="kb-stat__value--green">{{ pageStats.ready }}</strong>
      </div>
      <div class="kb-stat">
        <span class="kb-stat__label">本页处理中</span>
        <strong class="kb-stat__value--blue">{{ pageStats.running }}</strong>
      </div>
      <div class="kb-stat">
        <span class="kb-stat__label">本页失败</span>
        <strong class="kb-stat__value--red">{{ pageStats.failed }}</strong>
      </div>
    </div>

    <section class="sd-card">
      <div class="kb__filters">
        <el-input
          v-model="query.keyword"
          class="kb__search"
          placeholder="搜索标题"
          clearable
          @keyup.enter="handleSearch"
          @clear="handleSearch"
        >
          <template #prefix>
            <el-icon><Search /></el-icon>
          </template>
        </el-input>

        <el-select
          v-model="query.category"
          class="kb__status"
          placeholder="全部分类"
          clearable
          filterable
          allow-create
          default-first-option
        >
          <el-option v-for="item in KB_CATEGORIES" :key="item" :label="item" :value="item" />
        </el-select>

        <el-select v-model="query.status" class="kb__status" placeholder="全部状态">
          <el-option
            v-for="item in STATUS_FILTERS"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>

        <el-button @click="handleSearch">查询</el-button>
        <el-button text @click="handleReset">重置</el-button>
      </div>

      <el-table v-loading="loading" :data="records" style="width: 100%">
        <el-table-column label="文章" min-width="300">
          <template #default="{ row }">
            <div class="kb-cell">
              <span class="kb-cell__title">{{ row.title }}</span>
              <em class="kb-cell__meta">
                <template v-if="row.category">{{ row.category }} · </template>
                v{{ row.version }} · 更新于 {{ formatShortDateTime(row.updatedAt) }}
                <template v-if="row.source"> · {{ row.source }}</template>
              </em>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="112">
          <template #default="{ row }">
            <el-tooltip
              :content="row.status === 'FAILED' ? row.errorMessage || statusMeta(row.status).hint : statusMeta(row.status).hint"
              placement="top"
            >
              <span class="kb-status" :class="`kb-status--${statusMeta(row.status).variant}`">
                {{ statusMeta(row.status).label }}
              </span>
            </el-tooltip>
          </template>
        </el-table-column>

        <el-table-column label="分块数" width="88" align="center">
          <template #default="{ row }">
            <span class="mono kb-chunks">{{ row.chunkCount ?? 0 }}</span>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="210" align="right">
          <template #default="{ row }">
            <el-button text type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button
              text
              type="primary"
              size="small"
              :disabled="row.status === 'INDEXING' || row.status === 'PARSING'"
              @click="rebuild(row)"
            >
              重建索引
            </el-button>
            <el-button text type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>

        <template #empty>
          <div class="kb-empty">
            <el-icon><Collection /></el-icon>
            <p>还没有匹配的知识文章</p>
            <el-button size="small" @click="openCreate">新建第一篇</el-button>
          </div>
        </template>
      </el-table>

      <div class="kb__pagination">
        <span class="kb__range">{{ rangeText }}</span>
        <el-pagination
          :current-page="query.page"
          :page-size="query.size"
          :page-sizes="PAGE_SIZES"
          :total="total"
          layout="sizes, prev, pager, next"
          background
          @current-change="handlePageChange"
          @size-change="handleSizeChange"
        />
      </div>
    </section>

    <!-- 编辑抽屉 -->
    <el-drawer
      v-model="drawerVisible"
      :title="drawerTitle"
      size="560px"
      :before-close="closeDrawer"
      class="kb-drawer"
    >
      <div class="kb-form">
        <el-form label-position="top">
          <el-form-item label="标题" required>
            <el-input
              v-model="form.title"
              maxlength="255"
              show-word-limit
              placeholder="例如：DS2208 扫码枪驱动安装与故障排查"
            />
          </el-form-item>

          <el-form-item label="分类">
            <el-select
              v-model="form.category"
              class="kb-form__category"
              filterable
              allow-create
              default-first-option
              clearable
              placeholder="选择或输入分类"
            >
              <el-option v-for="item in KB_CATEGORIES" :key="item" :label="item" :value="item" />
            </el-select>
          </el-form-item>

          <el-form-item label="来源">
            <el-input v-model="form.source" maxlength="255" placeholder="例如：厂商手册 V2" />
          </el-form-item>

          <el-form-item label="正文（Markdown）" required>
            <el-input
              v-model="form.content"
              type="textarea"
              :rows="13"
              placeholder="支持 Markdown，# 标题、- 列表、1. 步骤"
              class="kb-form__content"
            />
          </el-form-item>

          <el-form-item v-if="currentArticle?.fileUrl" label="原始文件">
            <a class="kb-file" :href="currentArticle.fileUrl" target="_blank" rel="noopener">
              <el-icon><Document /></el-icon>
              下载原文件
            </a>
            <p class="kb-file__hint">上传文档的正文由解析生成；如需替换内容，请删除后重新上传。</p>
          </el-form-item>
        </el-form>

        <div v-if="!isCreating && currentArticle" class="kb-form__status">
          <span>当前索引状态</span>
          <span class="kb-status" :class="`kb-status--${statusMeta(currentArticle.status).variant}`">
            {{ statusMeta(currentArticle.status).label }}
          </span>
          <em v-if="currentArticle.status === 'FAILED' && currentArticle.errorMessage" class="kb-form__error">
            {{ currentArticle.errorMessage }}
          </em>
        </div>
      </div>

      <template #footer>
        <div class="kb-form__footer">
          <el-button @click="closeDrawer">取消</el-button>
          <el-button :loading="saving" @click="save()">保存</el-button>
          <el-button type="primary" :loading="saving" @click="save(true)">保存并索引</el-button>
        </div>
      </template>
    </el-drawer>

    <!-- 上传文档弹窗 -->
    <el-dialog
      v-model="uploadDialog.visible"
      title="上传文档并入库"
      width="480px"
      :close-on-click-modal="false"
    >
      <el-form label-position="top">
        <el-form-item label="文件">
          <span class="kb-upload-file">
            {{ uploadDialog.file?.name }}
            <em>{{ Math.ceil((uploadDialog.file?.size || 0) / 1024) }} KB</em>
          </span>
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="uploadDialog.title" maxlength="255" placeholder="不填则使用文件名" />
        </el-form-item>
        <el-form-item label="分类">
          <el-select
            v-model="uploadDialog.category"
            class="kb-form__category"
            filterable
            allow-create
            default-first-option
            clearable
            placeholder="选择或输入分类"
          >
            <el-option v-for="item in KB_CATEGORIES" :key="item" :label="item" :value="item" />
          </el-select>
        </el-form-item>
        <el-form-item label="来源">
          <el-input v-model="uploadDialog.source" maxlength="255" placeholder="例如：厂商手册 V2" />
        </el-form-item>
      </el-form>
      <p class="kb-upload-tip">上传后后端异步解析、分块与索引，状态自动刷新，期间可关闭本页。</p>
      <template #footer>
        <el-button @click="uploadDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="uploadDialog.submitting" @click="submitUpload">
          上传并解析
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.kb {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.kb__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.kb__actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.kb__title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
}

.kb__desc {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--sd-text-muted);
}

/* 概览 */
.kb__stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.kb-stat {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 13px 18px;
  border-radius: 12px;
  background: var(--sd-card);
  box-shadow: var(--sd-shadow);
}

.kb-stat__label {
  font-size: 12px;
  color: var(--sd-text-secondary);
}

.kb-stat strong {
  font-size: 20px;
  font-weight: 600;
}

.kb-stat__value--green {
  color: var(--sd-green);
}

.kb-stat__value--blue {
  color: var(--sd-primary);
}

.kb-stat__value--red {
  color: var(--sd-red);
}

/* 筛选 */
.kb__filters {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}

.kb__search {
  width: 280px;
}

.kb__status {
  width: 140px;
}

/* 表格 */
.kb-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.kb-cell__title {
  font-size: 13px;
  color: var(--sd-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.kb-cell__meta {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.kb-chunks {
  font-size: 12px;
  color: var(--sd-text-secondary);
}

/* 分页 */
.kb__pagination {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 14px;
}

.kb__range {
  font-size: 12px;
  color: var(--sd-text-muted);
}

/* 状态标签 */
.kb-status {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 9px;
  border-radius: 6px;
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  background: #f2f5fa;
  color: #6b7a90;
}

.kb-status--pending {
  background: #f2f5fa;
  color: #6b7a90;
}

.kb-status--running {
  background: #e8f0ff;
  color: #1d4ed8;
}

.kb-status--ready {
  background: var(--sd-green-soft);
  color: var(--sd-green);
}

.kb-status--failed {
  background: var(--sd-red-soft);
  color: var(--sd-red);
}

/* 空状态 */
.kb-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 34px 0;
  color: var(--sd-text-muted);
  font-size: 22px;
}

.kb-empty p {
  margin: 0;
  font-size: 12px;
}

/* 抽屉表单 */
.kb-form {
  display: flex;
  flex-direction: column;
  height: 100%;
}

.kb-form__category {
  width: 100%;
}

.kb-form__content :deep(textarea) {
  font-family: Consolas, 'Courier New', monospace;
  font-size: 12px;
  line-height: 1.8;
}

.kb-file {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--sd-primary);
  text-decoration: none;
}

.kb-file__hint {
  margin: 6px 0 0;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.kb-form__status {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 4px;
  font-size: 12px;
  color: var(--sd-text-muted);
}

.kb-form__error {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-red);
}

.kb-form__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

/* 上传弹窗 */
.kb-upload-file {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  color: var(--sd-text);
}

.kb-upload-file em {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.kb-upload-tip {
  margin: 0;
  font-size: 11px;
  line-height: 1.7;
  color: var(--sd-text-muted);
}

@media (max-width: 1100px) {
  .kb__stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .kb__filters {
    flex-wrap: wrap;
  }
}
</style>
