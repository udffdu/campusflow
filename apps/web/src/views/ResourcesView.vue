<script setup lang="ts">
import {useLiveRefresh} from '../live'
import { computed, onMounted, ref, watch } from 'vue'
import { allPages, api, message } from '../api'
import { can, inScope, session } from '../session'
import { bookingScopeNames, dateTime, featureName, spaceTypes, type BookingScope, type Department, type OpeningHour, type Space } from '../types'
import { useList } from '../useList'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
const {data,loading,error,load}=useList<Space>();const page=ref(0);const type=ref('CAMPUS');const query=ref('');const departments=ref<Department[]>([])
const open=ref(false);const editing=ref<Space|null>(null);const detail=ref<Space|null>(null);const busy=ref(false);const formError=ref('');const copied=ref(false)
const form=ref({type:'ROOM',parentId:'',code:'',name:'',departmentId:'',capacity:40,features:'',openingHours:[] as OpeningHour[],active:true,bookingScope:'DEPARTMENT' as BookingScope,powerOutlet:false})
const levels=['CAMPUS','BUILDING','ROOM','SEAT']
const directory=ref<Space[]>([])
const directoryError=ref('')
const byId=computed(()=>new Map(directory.value.map(item=>[item.id,item])))
const locationId=ref('')
const selected=ref<string[]>([])
const ancestors=computed(()=>levels.slice(0,levels.indexOf(form.value.type)))
function path(space:Space){
  const nodes=[space]
  while(nodes[0].parentId && nodes.length<levels.length){
    const parent=byId.value.get(nodes[0].parentId)
    if(!parent) break
    nodes.unshift(parent)
  }
  return nodes
}
function location(space:Space,includeSelf=false){
  const nodes=path(space)
  if(!includeSelf) nodes.pop()
  return nodes.map(node=>node.name).join(' / ') || (space.parentId?'上级未加载':'—')
}
const current=computed(()=>byId.value.get(locationId.value))
const crumbs=computed(()=>current.value?path(current.value):[])
function browse(kind:string,parent=''){
  locationId.value=parent
  type.value=kind
  query.value=''
  page.value=0
}
function enter(node:Space){browse(levels[levels.indexOf(node.type)+1],node.id)}
function choices(kind:string,index:number){
  return directory.value.filter(item=>item.type===kind && item.effectiveActive &&
    item.parentId===(index?selected.value[index-1] || '':null) &&
    (kind!=='ROOM'||inScope(item.departmentId)))
}
function selectParent(index:number,id:string){
  selected.value=[...selected.value.slice(0,index),id]
  form.value.parentId=selected.value[ancestors.value.length-1] || ''
  if(form.value.type==='SEAT') form.value.departmentId=byId.value.get(form.value.parentId)?.departmentId??''
}
async function refreshDirectory(){
  directoryError.value=''
  try{
    const lists=await Promise.all(levels.slice(0,3).map(kind=>allPages<Space>(`/resources?type=${kind}`)))
    directory.value=lists.flat()
    departments.value=await api<Department[]>('/departments')
  }catch(e){directoryError.value=message(e)}
}
const availableTypes=computed(()=>session.user?.roles.includes('ADMIN')?spaceTypes:{ROOM:'教室',SEAT:'座位'})
function deptName(id:string|null){return departments.value.find(d=>d.id===id)?.name??(id?'院系未加载':'—')}
function reload(){return load(`/resources?page=${page.value}&size=20&type=${type.value}${locationId.value?'&parentId='+locationId.value:''}&q=${encodeURIComponent(query.value)}`)}
let timer:ReturnType<typeof setTimeout>
watch(query,()=>{clearTimeout(timer);timer=setTimeout(()=>{page.value=0;void reload()},300)})
watch([type,locationId,page],reload)
onMounted(()=>{void reload();void refreshDirectory()})
function create(){
  editing.value=null
  formError.value=''
  const kind=Object.hasOwn(availableTypes.value,type.value)?type.value:'ROOM'
  form.value={type:kind,parentId:'',code:'',name:'',departmentId:'',capacity:0,features:'',openingHours:[],active:true,bookingScope:'DEPARTMENT',powerOutlet:false}
  changeType()
  open.value=true
}
async function edit(space:Space){editing.value=space;formError.value='';form.value={type:space.type,parentId:space.parentId??'',code:space.code,name:space.name,departmentId:space.departmentId??'',capacity:space.capacity,features:space.features.filter(f=>f!=='POWER_OUTLET').join('，'),openingHours:space.openingHours.map(h=>({...h,start:h.start.slice(0,5),end:h.end.slice(0,5)})),active:space.active,bookingScope:space.bookingScope??'DEPARTMENT',powerOutlet:space.features.includes('POWER_OUTLET')};open.value=true}
function changeType(){
  const kind=form.value.type
  form.value.parentId=''
  form.value.departmentId=kind==='ROOM'?session.user?.departmentId??'':''
  form.value.capacity=kind==='SEAT'?1:kind==='ROOM'?40:0
  form.value.openingHours=[]
  form.value.bookingScope='DEPARTMENT'
  form.value.powerOutlet=false
  selected.value=[]
  for(const [i,node] of crumbs.value.entries()){
    if(ancestors.value[i]!==node.type || !choices(node.type,i).some(item=>item.id===node.id)) break
    selectParent(i,node.id)
  }
}
async function save(){
  if(!editing.value && ancestors.value.length && !form.value.parentId){
    formError.value='请逐级选择所属空间'
    return
  }
  busy.value=true;formError.value='';try{const features=form.value.features.split(/[,，]/).map(s=>s.trim()).filter(s=>s&&s!=='POWER_OUTLET');if(form.value.type==='SEAT'&&form.value.powerOutlet)features.push('POWER_OUTLET');const body={name:form.value.name,capacity:form.value.capacity,features:[...new Set(features)],openingHours:form.value.openingHours,active:form.value.active,...(form.value.type==='ROOM'?{bookingScope:form.value.bookingScope}:{})};if(editing.value)await api(`/resources/${editing.value.id}`,'PUT',{...body,expectedVersion:editing.value.version});else await api('/resources','POST',{...body,type:form.value.type,parentId:form.value.parentId||null,code:form.value.code,departmentId:['ROOM','SEAT'].includes(form.value.type)?form.value.departmentId:null});open.value=false
    await refreshDirectory()
    if(!editing.value) browse(form.value.type,form.value.parentId)
    await reload()}catch(e){formError.value=message(e)}finally{busy.value=false}}
async function copyId(id:string){try{await navigator.clipboard.writeText(id);copied.value=true}catch{copied.value=false}}
useLiveRefresh(async()=>{
  if(open.value)return
  await refreshDirectory()
  const currentDetail=detail.value
  if(currentDetail){
    const updated=await api<Space>('/resources/'+currentDetail.id)
    if(detail.value===currentDetail)detail.value=updated
  }
})
</script>
<template><div class="page-heading"><div><div class="eyebrow">CAMPUS / SPACES</div><h1>空间资源</h1><p>按校区 → 楼栋 → 教室 → 座位逐级查看。归属院系表示管理单位。</p></div><button v-if="can('spaces.write')" class="button" @click="create"><Icon name="plus" :size="17"/>新增空间</button></div><div class="info-strip"><Icon name="shield" :size="18"/><p>这里维护基础信息与开放规则。预约占用、审批和维修限制由各业务模块管理。</p></div><section class="panel">
<p v-if="directoryError" role="alert" class="form-error">{{directoryError}} <button class="text-link" @click="refreshDirectory">重新加载目录</button></p>
<nav class="space-path" aria-label="空间路径">
  <button class="text-link" @click="browse('CAMPUS')">全部校区</button>
  <template v-for="node in crumbs" :key="node.id">
    <span>›</span><button class="text-link" @click="enter(node)">{{node.name}}</button>
  </template>
  <template v-if="locationId"><span>›</span><strong>{{spaceTypes[type]}}列表</strong></template>
</nav>
<div class="toolbar"><div v-if="!locationId" class="tab-filters" aria-label="资源类型"><button :class="{selected:!type}" @click="browse('')">全部</button><button v-for="(label,key) in spaceTypes" :key="key" :class="{selected:type===key}" @click="browse(String(key))">{{label}}</button></div><strong v-else>{{current?.name}} 下的{{spaceTypes[type]}}</strong><label class="search-input"><Icon name="search" :size="17"/><input v-model="query" aria-label="搜索空间名称或编号" placeholder="搜索名称或编号" maxlength="100"></label></div><PageState :loading="loading" :error="error" :empty="!data.items.length" empty-text="暂无匹配的空间" @retry="reload"><div class="table-scroll"><table><thead><tr><th>空间名称 / 编号</th><th>类型</th><th>所在位置</th><th>归属院系</th><th>容量</th><th>基础状态</th><th>更新时间</th><th class="align-right">操作</th></tr></thead><tbody><tr v-for="space in data.items" :key="space.id"><td><div class="entity-cell"><span class="entity-icon"><Icon :name="space.type==='SEAT'?'chair':'space'" :size="18"/></span><div><button v-if="space.type!=='SEAT'" class="text-link" @click="enter(space)">{{space.name}} ›</button><strong v-else>{{space.name}}</strong><small>{{space.code}}</small></div></div></td><td>{{spaceTypes[space.type]}}</td><td>{{location(space)}}</td><td>{{space.departmentId?deptName(space.departmentId):'—'}}</td><td>{{space.capacity||'—'}}</td><td><span class="badge" :class="{neutral:!space.effectiveActive}"><i/>{{space.effectiveActive?'启用':space.active?'上级停用':'已停用'}}</span></td><td class="muted nowrap">{{dateTime(space.updatedAt)}}</td><td class="align-right nowrap"><button class="text-link" @click="detail=space;copied=false">详情</button><button v-if="can('spaces.write')&&inScope(space.departmentId)" class="text-link" @click="edit(space)">编辑</button></td></tr></tbody></table></div><Pagination :page="page" :total="data.total" :size="20" @change="page=$event"/></PageState></section>
<Modal v-if="open" :title="editing?'编辑空间':'新增空间'" @close="open=false"><form class="form-body" @submit.prevent="save"><div class="form-grid"><label>类型<select v-model="form.type" :disabled="!!editing" @change="changeType"><option v-for="(label,key) in availableTypes" :key="key" :value="key">{{label}}</option></select></label><label>空间编号<input v-model="form.code" required maxlength="48" pattern="[A-Za-z0-9._-]+" :disabled="!!editing" placeholder="如 EIE-A101"><small>使用字母、数字、点、下划线或短横线</small></label></div><label>空间名称<input v-model="form.name" required maxlength="100" placeholder="如 信息楼 A101 教室"></label><p v-if="editing">空间路径　{{location(editing,true)}}</p>
<template v-else>
  <label v-for="(kind,i) in ancestors" :key="kind">所属{{spaceTypes[kind]}}
    <select :aria-label="'所属'+spaceTypes[kind]" :value="selected[i] || ''" required
      :disabled="i>0&&!selected[i-1]" @change="selectParent(i,($event.target as HTMLSelectElement).value)">
      <option value="" disabled>请选择{{spaceTypes[kind]}}</option>
      <option v-for="item in choices(kind,i)" :key="item.id" :value="item.id">{{item.name}} · {{item.code}}</option>
    </select>
    <small v-if="(!i||selected[i-1])&&!choices(kind,i).length">暂无可选{{spaceTypes[kind]}}，请先创建或启用对应空间。</small>
  </label>
</template>
<div class="form-grid"><label v-if="['ROOM','SEAT'].includes(form.type)">归属院系<select v-model="form.departmentId" required :disabled="!!editing||form.type==='SEAT'||!session.user?.roles.includes('ADMIN')"><option value="" disabled>请选择院系</option><option v-for="dep in departments" :key="dep.id" :value="dep.id">{{dep.name}}</option></select></label><label>容量<input v-model.number="form.capacity" type="number" required :min="['ROOM','SEAT'].includes(form.type)?1:0" :max="form.type==='SEAT'?1:10000"></label></div><label v-if="form.type==='ROOM'">预约开放范围<select v-model="form.bookingScope"><option value="DEPARTMENT">本院系可约</option><option value="CAMPUS">全校可约</option></select><small>归属院系用于管理资源，预约开放范围决定哪些成员可以预约。</small></label><label>空间属性<input v-model="form.features" maxlength="800" placeholder="投影仪，自习，电源插座"><small>用逗号分隔，最多 20 个，每个不超过 40 个字符。座位插座请使用下方勾选。</small></label><label v-if="form.type==='SEAT'" class="checkbox-label"><input v-model="form.powerOutlet" type="checkbox">有插座</label><div v-if="form.type==='ROOM'" class="hours-editor"><div class="section-heading"><label>每周开放时段</label><button type="button" class="text-link" @click="form.openingHours.push({day:1,start:'08:00',end:'22:00'})">+ 添加时段</button></div><p v-if="!form.openingHours.length" class="muted small-text">尚未配置开放时段，业务模块应视为未开放。</p><div v-for="(hour,index) in form.openingHours" :key="index" class="hours-row"><select v-model.number="hour.day" :aria-label="`时段 ${index+1} 星期`"><option v-for="(day,i) in ['一','二','三','四','五','六','日']" :key="day" :value="i+1">星期{{day}}</option></select><input v-model="hour.start" type="time" required :aria-label="`时段 ${index+1} 开始`"><span>至</span><input v-model="hour.end" type="time" required :aria-label="`时段 ${index+1} 结束`"><button type="button" class="icon-button" aria-label="移除时段" @click="form.openingHours.splice(index,1)"><Icon name="close" :size="16"/></button></div></div><label class="checkbox-label"><input v-model="form.active" type="checkbox">启用此空间</label><p class="muted small-text">停用保留历史记录；上级停用时，下级空间同步不可用于新业务。</p><p v-if="formError" role="alert" class="form-error">{{formError}}</p><div class="form-actions"><button type="button" class="button secondary" @click="open=false">取消</button><button class="button" :disabled="busy">{{busy?'正在保存…':'保存空间'}}</button></div></form></Modal>
<Modal v-if="detail" :title="detail.name" @close="detail=null"><div class="form-body"><div class="detail-code"><span class="badge">{{spaceTypes[detail.type]}}</span><strong>{{detail.code}}</strong></div><dl class="detail-list"><dt>资源编号</dt><dd class="mono break">{{detail.id}} <button class="text-link" @click="copyId(detail.id)">{{copied?'已复制':'复制'}}</button></dd><dt>院系</dt><dd>{{deptName(detail.departmentId)}}</dd><dt>空间路径</dt><dd>{{location(detail,true)}}</dd><dt>容量</dt><dd>{{detail.capacity}}</dd><dt>基础状态</dt><dd>{{detail.effectiveActive?'启用':detail.active?'上级停用':'已停用'}}</dd><dt>版本</dt><dd>{{detail.version}}</dd><dt>属性</dt><dd>{{detail.features.map(featureName).join(' · ')||'未设置'}}</dd><template v-if="detail.type==='ROOM'"><dt>预约开放范围</dt><dd>{{bookingScopeNames[detail.bookingScope??'DEPARTMENT']}}</dd><dt>开放时段</dt><dd><p v-for="(hour,i) in detail.openingHours" :key="i">星期{{['一','二','三','四','五','六','日'][hour.day-1]}} {{hour.start.slice(0,5)}}—{{hour.end.slice(0,5)}}</p><span v-if="!detail.openingHours.length">未配置</span></dd></template></dl><div class="form-actions"><RouterLink v-if="detail.type==='ROOM'&&detail.effectiveActive&&can('spaces.write')&&inScope(detail.departmentId)" class="button" :to="`/room-checkin-display/${detail.id}`" @click="detail=null">打开签到码显示页</RouterLink><button class="button secondary" @click="detail=null">关闭</button></div></div></Modal></template>

<style scoped>
.space-path {display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:18px 24px 0;font-size:14px}
.space-path span {color:#87968d}
.space-path .text-link,.entity-cell .text-link {padding:0;margin:0;font-weight:600}
</style>
