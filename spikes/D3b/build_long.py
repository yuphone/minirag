#!/usr/bin/env python3
# D3b 语料：把 D2 的短文档合并成 4 篇长文档（2,000–10,000 字），并给 10 道带"事实串"的题
# 事实串用于判命中，避免合并后按文档判 recall 失去意义。
"""D3b 语料构造：把 26 篇短文档合并成 4 本长手册（2,000–10,000 字），供切块对比使用。"""
import json, pathlib, re

ROOT = pathlib.Path(__file__).resolve().parents[2]
SRC = ROOT / "spikes" / "D2" / "corpus"
OUT = ROOT / "spikes" / "D3b" / "long"
if not OUT.exists():
    OUT.mkdir(parents=True)

GROUPS = {
    "manual-customer.md": ("客户与合同手册", ["account-open", "permission", "offboard", "contract", "export", "onboard", "training"]),
    "manual-finance.md": ("财务与采购手册", ["refund", "invoice", "quote", "expense", "purchase", "vendor"]),
    "manual-ops.md": ("交付与运维手册", ["deploy", "incident", "monitor", "backup", "change", "drill", "log"]),
    "manual-risk.md": ("安全与合规手册", ["security", "residency", "sla", "manual", "faq", "cs"]),
}

def strip_review(text):
    return re.split(r"^## 要点回顾\s*$", text, flags=re.M)[0].rstrip()

for name, (title, stems) in GROUPS.items():
    parts = [f"# {title}", "", f"文档编号：{name.replace('.md','').upper()}-2026　版本：v1.0　归属：内容负责人", ""]
    for i, stem in enumerate(stems, 1):
        body = (SRC / f"{stem}.md").read_text(encoding="utf-8")
        lines = body.splitlines()
        # 丢掉原标题行，章节标题降一级
        lines = [ln for ln in lines if ln.strip()][1:]
        lines = [("## 第%d章 " % i) + ln[3:] if ln.startswith("## ") else ln for ln in lines]
        parts.extend(lines)
        parts.append("")
    (OUT / name).write_text("\n".join(parts), encoding="utf-8")

QS = [
    ("服务开通后多久内可以全额退款？", "七日内可全额退款"),
    ("一百个账号以上打几折？", "一百个以上八五折"),
    ("一线城市住宿标准是多少？", "一线城市每晚不超过六百元"),
    ("一级故障多久内响应？", "一级十五分钟内响应"),
    ("导出日志要保留多久？", "保留不少于十二个月"),
    ("对外问答的可用率承诺是多少？", "对外问答"),
    ("备份任务连续失败几次要当日排查？", "连续两次失败须当日排查"),
    ("变更要避开哪些时间段？", "九点至十一点"),
    ("演练多久一次、模拟什么场景？", "模拟非工作时间误发布"),
    ("数据驻留的范围包括哪些？", "原文、切片、检索向量"),
]
(ROOT / "spikes" / "D3b" / "questions.json").write_text(
    json.dumps([{"q": q, "fact": f} for q, f in QS], ensure_ascii=False, indent=2), encoding="utf-8")

for p in sorted(OUT.glob("*.md")):
    print(p.name, len(p.read_text(encoding="utf-8")), "chars")
