import StageStateNotice from '../components/StageStateNotice'
import StageSurface from '../components/StageSurface'
import type { StageDrawerProps } from '../types'

export default function PerformanceOptimization({ visible, onClose }: StageDrawerProps) {
  return (
    <StageSurface title={{ title: '性能优化' }} visible={visible} onClose={onClose}>
      <StageStateNotice
        startup
        variant="unavailable"
        title="性能优化在迁移流程内运行"
        description="性能优化为 AI 迁移三步流程的第③步：请在迁移抽屉完成 AI 迁移与构建验证后，在第③步发起。"
      />
    </StageSurface>
  )
}
