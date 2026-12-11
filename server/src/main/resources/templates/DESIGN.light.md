---
version: alpha
name: Linear-light-adapted
description: "浅色版 Linear 设计规范（基于 getdesign.md 的 Linear DESIGN.md 暗色分析改写）。纯白画布 #ffffff，浅灰面板层级 #f7f8f8/#f5f6f6，近黑文字 #010102，保留 Linear 标志性薰衣草蓝 #5e6ad2 作为唯一彩色强调。整体气质延续 Linear 的极简、精确、工程感：细线边框、负字距标题、克制的色彩使用。"

# 说明：本文件是唯一视觉规范。
# 所有页面/组件的颜色、字号、圆角、间距都必须引用这里的 token，禁止随意取值。

colors:
  # 品牌色（唯一彩色强调，用于主按钮、选中态、链接、焦点环，禁止大面积铺色）
  primary: "#5e6ad2"
  on-primary: "#ffffff"
  primary-hover: "#4c55bd"        # 浅色主题下 hover 用深色（暗色主题才是变亮）
  primary-active: "#434ba8"
  primary-focus-ring: "rgba(94, 106, 210, 0.35)"
  primary-soft: "#eef0fb"         # 选中菜单项/标签的浅紫底

  # 文字（浅色主题：近黑为主，灰阶递减）
  ink: "#010102"                  # 主文字
  ink-muted: "#3c3f44"            # 次要文字
  ink-subtle: "#8a8f98"           # 辅助文字/占位符
  ink-tertiary: "#b3b7bf"         # 最弱文字/禁用

  # 背景（白画布 + 两级浅灰面板，层级靠明度不靠阴影）
  canvas: "#ffffff"
  surface-1: "#f7f8f8"            # 页面底色/登录页背景
  surface-2: "#f0f1f2"            # 输入框底、悬浮行
  surface-3: "#e8e9ec"            # 禁用底/分组底

  # 边框（细线分层，hairline 是默认边框色）
  hairline: "#ececee"
  hairline-strong: "#d9dadd"
  hairline-tertiary: "#c8cad0"

  # 反色（用于 primary 按钮文字、深色小块）
  inverse-canvas: "#010102"
  inverse-ink: "#ffffff"

  # 语义色
  semantic-success: "#27a644"
  semantic-success-soft: "#e6f4ea"
  semantic-danger: "#d64545"
  semantic-danger-soft: "#fbeaea"
  semantic-warning: "#b8860b"
  semantic-warning-soft: "#faf3e0"

typography:
  fontFamily: "'SF Pro Display','PingFang SC','Helvetica Neue','Microsoft YaHei',sans-serif"
  display-lg:    { fontSize: 56px, fontWeight: 600, lineHeight: 1.10, letterSpacing: -1.8px }
  display-md:    { fontSize: 40px, fontWeight: 600, lineHeight: 1.15, letterSpacing: -1.0px }
  headline:      { fontSize: 28px, fontWeight: 600, lineHeight: 1.20, letterSpacing: -0.6px }
  card-title:    { fontSize: 22px, fontWeight: 500, lineHeight: 1.25, letterSpacing: -0.4px }
  subhead:       { fontSize: 20px, fontWeight: 400, lineHeight: 1.40, letterSpacing: -0.2px }
  body:          { fontSize: 16px, fontWeight: 400, lineHeight: 1.50, letterSpacing: -0.05px }
  body-sm:       { fontSize: 14px, fontWeight: 400, lineHeight: 1.50, letterSpacing: 0 }
  caption:       { fontSize: 12px, fontWeight: 400, lineHeight: 1.40, letterSpacing: 0 }
  button:        { fontSize: 14px, fontWeight: 500, lineHeight: 1.20, letterSpacing: 0 }
  sidebar-item:  { fontSize: 14px, fontWeight: 500, lineHeight: 1.20, letterSpacing: 0 }

rounded:
  xs: 4px
  sm: 6px
  md: 8px
  lg: 12px
  xl: 16px
  pill: 9999px

spacing: [4, 8, 12, 16, 24, 32, 48, 64, 96]

shadow:
  sm: "0 1px 2px rgba(1, 1, 2, 0.05)"
  md: "0 2px 8px rgba(1, 1, 2, 0.08)"
  lg: "0 8px 24px rgba(1, 1, 2, 0.12)"   # 弹窗/下拉专用，普通面板不用阴影靠边框

components:
  button-primary: "bg primary, on-primary 文字, rounded.sm, padding 8px 16px, hover primary-hover, focus 2px primary-focus-ring"
  button-secondary: "bg canvas, 1px hairline-strong 边框, ink 文字, hover bg surface-2"
  input: "bg canvas, 1px hairline-strong 边框, rounded.sm, padding 8px 12px, body-sm; focus 边框 primary + 焦点环; 错误时边框 semantic-danger"
  sidebar: "宽 224px, bg surface-1, 右侧 1px hairline 边框; item 高 32px rounded.sm, 选中 bg primary-soft + primary 文字"
  card: "bg canvas, 1px hairline 边框, rounded.lg, 内边距 24px, shadow.sm"
  login-card: "宽 400px, 居中, bg canvas, 1px hairline 边框, rounded.xl, shadow.md, 内边距 32px"
