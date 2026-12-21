<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import api from '../api'
import { statusLabel } from '../utils/status'
defineEmits(['download'])
const filters = reactive({source:'',dataset:'',period:'',state:'',processing:'',from:'',until:''})
const page = ref<any>({rows:[],scopes:[]})
const summary=ref<any[]>()
async function aggregate() {
  summary.value=await api.get('/report-progress/summary',{params:{dataset:filters.dataset,source:filters.source,from:filters.from,until:filters.until}})
}
const events = ref<any[]>()
const spec = ref<number>()
const source = ref('')
const datasets=['DIAGNOSIS','PATHOLOGY','PATHOLOGY_PACKAGE','PATIENT','VISIT','LAB','EXAM','OPERATION','MEDICATION']
const periods: Record<string,string> = {PREVIOUS_HOUR:'上小时',PREVIOUS_DAY:'昨日',PREVIOUS_WEEK:'上周',PREVIOUS_MONTH:'上月'}
const stats=computed(()=>page.value.rows.reduce((sum:any,r:any)=>{
  sum.total+=Number(r.total_count||0)
  sum.confirmed+=Number(r.success_count||0)
  sum.errors+=Number(r.invalid_count||0)
  return sum
},{total:0,confirmed:0,errors:0}))
async function load(before=0) {
  page.value=await api.get('/report-progress',{params:{...filters,before}})
}
async function saveScope() {
  await api.post('/report-progress/scope/'+spec.value,{source:source.value})
  await load()
  ElMessage.success('来源范围已保存，新任务将使用此配置')
}
function selectSpec(id:number) {
  source.value=page.value.scopes.find((s:any)=>s.id===id)?.source_code||''
}
async function history(jobId:number) {
  events.value=await api.get('/report-progress/events',{params:{jobId}})
}
onMounted(()=>load())
</script>
<template>
  <section class="data-panel">
    <h3>周期任务来源范围 · {{page.institution}}</h3>
    <el-space wrap>
      <el-select v-model="spec" placeholder="选择上报规范" style="width:260px" @change="selectSpec">
        <el-option v-for="s in page.scopes" :key="s.id" :label="s.spec_name+' · '+s.version" :value="s.id"/>
      </el-select>
      <el-input v-model.trim="source" placeholder="来源编码，留空表示全部"/>
      <el-button :disabled="!spec" @click="saveScope">保存来源范围</el-button>
    </el-space>
    <p>诊断使用数据源编码，病理使用关联患者的来源。范围在新任务创建时锁定。</p>
    <h3>上报过程与归集</h3>
    <el-space wrap>
      <el-input v-model.trim="filters.source" style="width:140px" placeholder="来源编码" clearable/>
      <el-select v-model="filters.dataset" clearable placeholder="数据集" style="width:155px"><el-option v-for="d in datasets" :key="d" :value="d"/></el-select>
      <el-select v-model="filters.period" clearable placeholder="统计周期" style="width:130px"><el-option v-for="(label,key) in periods" :key="key" :value="key" :label="label"/></el-select>
      <el-select v-model="filters.processing" clearable placeholder="预审结果" style="width:130px"><el-option v-for="s in ['PASSED','BLOCKED']" :key="s" :value="s" :label="statusLabel(s)"/></el-select>
      <el-select v-model="filters.state" clearable placeholder="任务状态" style="width:155px"><el-option v-for="s in ['WAITING','READY','GENERATED','REPORTING','DELIVERY_UNKNOWN','SUCCESS','FAILED','BLOCKED']" :key="s" :value="s" :label="statusLabel(s)"/></el-select>
      <el-date-picker v-model="filters.from" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="周期开始下限"/>
      <el-date-picker v-model="filters.until" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="周期结束上限"/>
      <el-button type="primary" @click="load()">查询</el-button>
      <el-button :disabled="!filters.from||!filters.until||!filters.dataset||filters.dataset==='PATHOLOGY_PACKAGE'" @click="aggregate">按来源归集业务数据</el-button>
    </el-space>
    <el-dialog :model-value="!!summary" title="周期内业务数据归集" @close="summary=undefined">
      <p>{{page.institution}} · {{filters.dataset}} · {{filters.from}} 至 {{filters.until}}（不含结束时间）</p>
      <p>按来源和业务时间统计入库记录。确认指该记录曾获得接收确认。正式导出仍须通过规范预审和编码核准。</p>
      <el-table :data="summary">
        <el-table-column prop="source_code" label="来源"/>
        <el-table-column label="质量"><template #default="{row}">{{row.processing==='QUALITY'?'异常待处理':'待规范预审'}}</template></el-table-column>
        <el-table-column label="上报"><template #default="{row}">{{row.delivery==='CONFIRMED'?'曾确认':'尚未确认'}}</template></el-table-column>
        <el-table-column prop="quantity" label="数量"/>
      </el-table>
    </el-dialog>
    <p>本页 {{page.rows.length}} 个任务 · 生成 {{stats.total}} 条 · 确认 {{stats.confirmed}} 条 · 预审异常 {{stats.errors}} 条</p>
    <el-table :data="page.rows">
      <el-table-column label="任务 / 编号" min-width="215"><template #default="{row}">{{row.task_name||row.spec_name}}<br>{{row.job_no}}</template></el-table-column>
      <el-table-column label="范围" min-width="185"><template #default="{row}">{{row.dataset}} · {{row.source_code||'全部 / 指定记录'}}<br>{{periods[row.period_type]}} {{row.period_start}}<br>{{row.period_end}}</template></el-table-column>
      <el-table-column label="计划 / 实际开始 / 完成" min-width="180"><template #default="{row}">{{row.scheduled_at}}<br>{{row.started_at}}<br>{{row.finished_at}}</template></el-table-column>
      <el-table-column label="执行方式" min-width="165"><template #default="{row}">{{row.execution_kind}}<br>{{row.execution_mode==='GENERATE_ONLY'?'仅生成':'生成并发送'}} · {{row.format||row.file_format}}</template></el-table-column>
      <el-table-column label="预审 / 生成 / 确认" min-width="135"><template #default="{row}">{{row.checked_count||0}} / {{row.total_count||0}} / {{row.success_count||0}}</template></el-table-column>
      <el-table-column label="状态及原因" min-width="180"><template #default="{row}">{{statusLabel(row.state)}} {{row.reason_code}}<br>{{row.detail}}</template></el-table-column>
      <el-table-column label="操作" fixed="right" width="150"><template #default="{row}">
        <el-button link type="primary" @click="history(row.id)">执行历史</el-button>
        <el-button v-if="row.batch_id" link @click="$emit('download',{...row,id:row.batch_id})">下载</el-button>
      </template></el-table-column>
    </el-table>
    <el-button v-if="page.rows.length===100" @click="load(page.rows[99].id)">下一页</el-button>
    <el-dialog :model-value="!!events" title="执行历史" width="80%" @close="events=undefined">
      <el-table :data="events">
        <el-table-column prop="created_at" label="时间" width="210"/>
        <el-table-column prop="actor" label="执行人"/>
        <el-table-column prop="stage" label="阶段"/>
        <el-table-column prop="quantity" label="记录数"/>
        <el-table-column label="结果"><template #default="{row}">{{statusLabel(row.result)}}</template></el-table-column>
        <el-table-column prop="reason_code" label="原因类别" min-width="145"/>
        <el-table-column prop="detail" label="执行详情" min-width="230"/>
      </el-table>
    </el-dialog>
  </section>
</template>
