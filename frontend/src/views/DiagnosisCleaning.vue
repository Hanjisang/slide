<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import api from '../api'

const kinds: Record<string,string> = {
  FIELD:'来源字段映射', KEY:'去重业务主键', TRIM:'去除首尾空格', UPPER:'转大写', REQUIRED:'必填检查',
  LENGTH:'最大长度', INTEGER:'整数转换', FORMAT:'正则校验', DATETIME:'日期时间标准化', ENUM:'诊断类型纠错', 'ICD-10':'ICD-10 编码映射'
}
const tips: Record<string,string> = {FIELD:'来源列名（小写）',LENGTH:'最大字符数',FORMAT:'完整匹配的正则表达式',DATETIME:'例如 yyyy/MM/dd HH:mm:ss',ENUM:'例如 {"门诊诊断":"门诊"}'}
const fields = ['source_id','patient_id','visit_id','diagnosis_code','diagnosis_name','diagnosis_time','diagnosis_type']
const rules = ref<any[]>([])
const results = ref<any[]>([])
const source = ref('')
const status = ref('')
const form = ref<any>()
const legacy=ref<any[]>()
async function unverified(after=0) {
  legacy.value=await api.get('/cleaning/legacy',{params:{after}})
}
async function approve(id:number) {
  await api.post('/cleaning/legacy/'+id,{source:source.value})
  await unverified()
  await load()
  ElMessage.success('已保留历史原件，并登记核准结果')
}
const detail = ref<any>()
const visible = computed(() => rules.value.filter(r => !source.value || r.source_code === source.value))
const labels:Record<string,string> = {LEGACY:'历史核准',PASSED:'通过', DUPLICATE:'重复保留原件', PENDING:'待处理', INVALID:'校验失败'}
async function load(before=0) {
  rules.value = await api.get('/cleaning/rules')
  results.value = await api.get('/cleaning/results',{params:{source:source.value,status:status.value,before}})
}
function edit(row?:any,kind='TRIM') {
  form.value = {id:row?.id,revision:row?.revision||0,source:row?.source_code||source.value,kind:row?.kind||kind,
    field:row?.field_name||'diagnosis_code',argument:row?.argument||'',sourceName:row?.source_name||'',
    targetCode:row?.target_code||'',targetName:row?.target_name||'',version:row?.dict_version||'',enabled:row?!!row.enabled:true}
}
async function save() {
  await api.post('/cleaning/rules',form.value)
  form.value=undefined
  await load()
  ElMessage.success('规则版本已保存')
}
async function retry(id:number) {
  const outcome:string=await api.post('/cleaning/results/'+id+'/retry')
  ElMessage.info(labels[outcome] || outcome)
  status.value=''
  await load()
}
async function history(id:number) {
  detail.value=(await api.get('/cleaning/rules/'+id+'/history')).map((r:any)=>({...r,definition:JSON.parse(r.definition)}))
}
onMounted(()=>load())
</script>
<template>
  <section class="data-panel">
    <el-space wrap>
      <el-input v-model.trim="source" clearable placeholder="数据源编码" />
      <el-select v-model="status" clearable placeholder="处理结果" style="width:160px">
        <el-option v-for="(v,k) in labels" :key="k" :label="v" :value="k"/>
      </el-select>
      <el-button @click="load()">查询</el-button>
      <el-button @click="edit()">新增清洗规则</el-button>
      <el-button type="primary" @click="edit(undefined,'ICD-10')">新增编码映射</el-button>
      <el-button @click="unverified()">历史诊断核准</el-button>
    </el-space>
    <el-dialog :model-value="!!legacy" title="历史诊断核准" width="75%" @close="legacy=undefined">
      <p>核实来源系统与原始编码名称后，输入数据源编码，按已启用的映射核准。此操作保留原件。</p>
      <el-input v-model.trim="source" placeholder="核准使用的数据源编码"/>
      <el-table :data="legacy" max-height="400">
        <el-table-column prop="id" label="编号"/>
        <el-table-column prop="source_system" label="原始来源"/>
        <el-table-column prop="source_id" label="来源主键"/>
        <el-table-column prop="diagnosis_code" label="原始编码"/>
        <el-table-column prop="diagnosis_name" label="原始名称"/>
        <el-table-column label="操作"><template #default="{row}"><el-button :disabled="!source" @click="approve(row.id)">确认核准</el-button></template></el-table-column>
      </el-table>
      <el-button v-if="legacy?.length===100" @click="unverified(legacy[99].id)">下一页</el-button>
    </el-dialog>
    <h3>诊断清洗与标准编码</h3>
    <p>按编号顺序清洗，再按来源、编码和名称匹配 ICD-10。默认以数据源编码和 source_id 去重。请使用经核准的字典版本。</p>
    <el-table :data="visible" max-height="300">
      <el-table-column prop="id" label="编号" width="70"/>
      <el-table-column prop="source_code" label="来源"/>
      <el-table-column label="规则" min-width="145"><template #default="{row}">{{kinds[row.kind]}}</template></el-table-column>
      <el-table-column prop="field_name" label="字段" min-width="150"/>
      <el-table-column label="参数 / 来源编码" min-width="150"><template #default="{row}">{{row.argument}} {{row.source_name}}</template></el-table-column>
      <el-table-column label="标准编码及版本" min-width="170"><template #default="{row}">{{row.target_code}} {{row.target_name}} {{row.dict_version}}</template></el-table-column>
      <el-table-column label="状态"><template #default="{row}">{{row.enabled?'启用':'停用'}}</template></el-table-column>
      <el-table-column label="维护" width="130"><template #default="{row}"><el-button link @click="edit(row)">编辑</el-button><el-button link @click="history(row.id)">版本</el-button></template></el-table-column>
    </el-table>
    <h3>转换结果与异常处理</h3>
    <el-table :data="results">
      <el-table-column prop="id" label="编号" width="75"/>
      <el-table-column prop="log_id" label="采集批次" width="90"/>
      <el-table-column prop="source_code" label="来源"/>
      <el-table-column prop="created_at" label="处理时间" min-width="175"/>
      <el-table-column label="结果"><template #default="{row}">{{row.next_id?'已重处理 #'+row.next_id:labels[row.status]}}</template></el-table-column>
      <el-table-column prop="reason" label="原因" min-width="190"/>
      <el-table-column label="操作" width="175"><template #default="{row}">
        <el-button link type="primary" @click="detail=row">原始与转换对照</el-button>
        <el-button v-if="row.status==='PENDING'&&!row.next_id" link @click="retry(row.id)">重处理</el-button>
      </template></el-table-column>
    </el-table>
    <el-button v-if="results.length===100" @click="load(results[99].id)">下一页</el-button>
    <el-dialog :model-value="!!form" title="诊断处理规则" width="550px" @close="form=undefined">
      <el-form v-if="form" label-width="125px">
        <el-form-item label="数据源编码"><el-input v-model.trim="form.source" :disabled="!!form.id"/></el-form-item>
        <el-form-item label="处理类型"><el-select v-model="form.kind" :disabled="!!form.id" @change="form.argument='';form.field='diagnosis_code'"><el-option v-for="(v,k) in kinds" :key="k" :label="v" :value="k"/></el-select></el-form-item>
        <template v-if="form.kind==='ICD-10'">
          <el-form-item label="来源编码"><el-input v-model="form.argument"/></el-form-item>
          <el-form-item label="来源名称"><el-input v-model="form.sourceName"/></el-form-item>
          <el-form-item label="ICD-10 编码"><el-input v-model.trim="form.targetCode"/></el-form-item>
          <el-form-item label="标准名称"><el-input v-model.trim="form.targetName"/></el-form-item>
          <el-form-item label="标准字典版本"><el-input v-model.trim="form.version"/></el-form-item>
        </template>
        <template v-else>
          <el-form-item label="目标字段"><el-select v-model="form.field"><el-option v-for="f in fields" :key="f" :value="f"/></el-select></el-form-item>
          <el-form-item v-if="tips[form.kind]" label="参数"><el-input v-model="form.argument" :placeholder="tips[form.kind]"/></el-form-item>
        </template>
        <el-form-item label="启用"><el-switch v-model="form.enabled"/></el-form-item>
        <el-form-item><el-button type="primary" @click="save">保存规则</el-button></el-form-item>
      </el-form>
    </el-dialog>
    <el-dialog :model-value="!!detail" title="处理追溯" @close="detail=undefined">
      <div v-if="detail && !Array.isArray(detail)" class="compare">
        <section v-for="(label,key) in {raw_data:'原始数据',output_data:'清洗转换结果',hit_rules:'处理规则编号与版本'}" :key="key">
          <strong>{{label}}</strong><pre>{{JSON.stringify(JSON.parse(detail[key]),null,2)}}</pre>
        </section>
      </div>
      <pre v-else>{{JSON.stringify(detail,null,2)}}</pre>
    </el-dialog>
  </section>
</template>
<style scoped>
.compare{display:grid;grid-template-columns:1fr 1fr;gap:14px}
pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#f4f8f7;padding:12px}
h3{margin:20px 0 10px}
</style>
