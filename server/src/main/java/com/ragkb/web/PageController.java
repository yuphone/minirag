package com.ragkb.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 占位页控制器：只负责把 bootstrap 阶段的"壳"渲染出来。
 *
 * 边界（见 ADR-0002）：
 * - 不做业务 UI，不查库、不调模型；
 * - 页面上明确写"未接业务"，避免被误当成可用功能；
 * - 后续 web-console / customer-portal 各自新增控制器，不往这里堆逻辑。
 */
@Controller
public class PageController {

    /**
     * GET /：渲染占位首页。
     *
     * @param model 传入版本与状态文案，供模板展示；不传任何用户数据
     * @return 模板名 index
     */
    @GetMapping("/")
    public String index(Model model) {
        model.addAttribute("version", "0.1.0");
        model.addAttribute("stage", "bootstrap");
        return "index";
    }
}
