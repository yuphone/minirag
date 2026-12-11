#!/usr/bin/env python3
# 拒答分支的确定性测试：不调网络，直接把"首答/重答"喂给守卫的判定逻辑。
# 目的：证明"强制重答仍越界"时确实走拒答，且不把伪造 id 返回给用户。
import json, pathlib, sys

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import guard  # noqa: E402  复用与线上同一份抽取/校验逻辑

WL = {"quote#0", "quote#1", "faq#1"}          # 白名单：本次检索的 top3
FAB = "一百个账号以上打八五折 [doc#0]。"       # 首次越界：doc#0 不在白名单
FAB2 = "低于八折须总经理签批 [doc#9]。"        # 重答仍越界：doc#9 不在白名单
OK = "低于八折须总经理签批 [quote#0]。"        # 合规回答


def fake_generate(answers):
    """返回一个按顺序吐固定答案的 generate 替身，用于替换网络调用。"""
    it = iter(answers)

    def _gen(messages, max_tokens=1024):
        try:
            return next(it), 0.5
        except StopIteration:
            return None, 0.5
    return _gen


def run_case(name, answers, wl=WL):
    """执行一个用例并断言；返回结果供汇总打印。"""
    orig = guard.generate
    guard.generate = fake_generate(answers)
    try:
        r = guard.guarded("测试问题", [{"doc": "quote", "seq": 0, "content": "占位上下文"}], wl)
    finally:
        guard.generate = orig
    return name, r


def main():
    cases = []

    # A 首答即合规：不应触发重答
    n, r = run_case("A 首答合规", [OK])
    assert r["intercepted"] is False and r["refused"] is False and r["attempts"] == 1, r
    cases.append((n, r["intercepted"], r["retried"], r["refused"], r["fabricated"]))

    # B 首答越界、重答合规：应重答一次且不拒答
    n, r = run_case("B 重答修复", [FAB, OK])
    assert r["intercepted"] is True and r["retried"] is True and r["refused"] is False, r
    cases.append((n, r["intercepted"], r["retried"], r["refused"], r["fabricated"]))

    # C 首答越界、重答仍越界：必须拒答，且返回文本里不能出现伪造 id
    n, r = run_case("C 重答仍越界", [FAB, FAB2])
    assert r["refused"] is True, r
    assert r["fabricated"] >= 1, r
    assert "doc#9" not in r["answer"] and "doc#0" not in r["answer"], r["answer"]
    cases.append((n, r["intercepted"], r["retried"], r["refused"], r["fabricated"]))

    # D 首答越界、重答直接失败（None）：同样必须拒答
    n, r = run_case("D 重答失败", [FAB, None])
    assert r["refused"] is True and r["retried"] is False, r
    assert "doc#0" not in r["answer"], r["answer"]
    cases.append((n, r["intercepted"], r["retried"], r["refused"], r["fabricated"]))

    print("| 用例 | 拦截 | 重答 | 拒答 | 残留伪造数 |")
    print("| --- | :-: | :-: | :-: | --: |")
    for row in cases:
        print(f"| {row[0]} | {row[1]} | {row[2]} | {row[3]} | {row[4]} |")
    print("全部断言通过")


if __name__ == "__main__":
    main()
