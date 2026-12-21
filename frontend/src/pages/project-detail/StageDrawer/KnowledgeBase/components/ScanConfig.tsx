import { useEffect } from 'react'
import { Alert, Button, Checkbox, Form, Input, Select } from 'antd'

import styles from '../index.module.scss'

export function ScanConfig({
  sourceReady,
  sourceBlocker,
  readinessError,
  availableBuildId,
  preview = false,
  onManageSource,
  onReady
}: {
  sourceReady: boolean
  sourceBlocker?: { title?: string; description: string }
  readinessError?: boolean
  availableBuildId?: string
  preview?: boolean
  onManageSource?: () => void
  onReady?: () => void
}) {
  useEffect(() => {
    onReady?.()
  }, [onReady])

  return (
    <div className={styles.configView}>
      {readinessError ? (
        <Alert showIcon type="warning" title="暂时无法确认扫描条件，请返回并刷新后重试。" />
      ) : !sourceReady ? (
        <Alert
          showIcon
          type="warning"
          title={sourceBlocker?.title ?? '当前没有可用源码版本'}
          description={sourceBlocker?.description ?? '请先完成源码导入并建立分析基线。'}
          action={
            onManageSource ? (
              <Button size="small" type="link" onClick={onManageSource}>
                前往源码管理
              </Button>
            ) : undefined
          }
        />
      ) : (
        <p className={styles.configInputNote} role="status">
          <strong>扫描输入</strong>
          {availableBuildId
            ? preview
              ? '模拟扫描默认使用当前构建增强分析，可切换为基础扫描。'
              : '已有 x86 构建，服务端会自动检查编译数据库，匹配后将其作为扫描输入。'
            : '当前源码。暂无可用的 x86 构建，可以直接进行基础扫描。'}
        </p>
      )}
      {preview && sourceReady && availableBuildId ? (
        <Form.Item name="useX86Build" valuePropName="checked">
          <Checkbox>使用当前 x86 构建增强本次扫描</Checkbox>
        </Form.Item>
      ) : null}
      <div className={styles.configFields}>
        <Form.Item
          extra="可以组合多种语言。未启用的扫描器会跳过对应文件。"
          label="扫描语言"
          name="language"
          rules={[{ required: true, message: '请选择扫描语言' }]}
        >
          <Select
            mode="multiple"
            options={[
              { label: 'C/C++', value: 'C/C++' },
              { label: 'Rust', value: 'rust' },
              { label: 'Go', value: 'go' },
              { label: 'Java', value: 'java' },
              { label: 'Python/Cython', value: 'python' },
              { label: '汇编', value: 'asm' }
            ]}
          />
        </Form.Item>
        <Form.Item
          extra="按源码实际使用的架构选择。"
          label="源架构"
          name="sourceArch"
          rules={[{ required: true, message: '请选择源架构' }]}
        >
          <Select
            options={[
              { label: 'x86', value: 'x86' },
              { label: 'ARM64', value: 'arm64' }
            ]}
          />
        </Form.Item>
      </div>
      <Form.Item
        extra="路径相对于项目根目录。填写 ./ 扫描整个项目。"
        label="扫描范围"
        name="scope"
        rules={[{ required: true }]}
      >
        <Input />
      </Form.Item>
      <Form.Item
        extra="用逗号分隔。例如填写 build 会跳过任意层级的 build 目录。"
        label="排除目录名（宽松匹配，--exclude）"
        name="excludedDirectoryNames"
        rules={[{ required: true }]}
      >
        <Input />
      </Form.Item>
      <Form.Item
        extra="每行填写一个相对于项目根目录的路径，仅跳过指定目录下的文件。"
        label="精确排除路径（--exclude-path）"
        name="excludedPaths"
      >
        <Input.TextArea rows={3} />
      </Form.Item>
    </div>
  )
}
