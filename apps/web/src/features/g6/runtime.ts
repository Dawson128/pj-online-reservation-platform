import { useRead } from '../../shared/ui/requests'

export const componentNames = { web:'前端', reservation:'预约与空间', approval:'审批与身份', maintenance:'维修与通知' }
type Component = {
  name: keyof typeof componentNames; available:boolean; commit:string|null; tag:string|null
  imageDigest:string|null; startedAt:string|null; migrationVersions:string[]|null
  error:{message:string}|null
}
export function useRuntime() {
  const {state, load, clear} = useRead<{asOf:string; components:Component[]}>()
  return {state, clear, refresh: () => load('/api/m3/admin/runtime')}
}
