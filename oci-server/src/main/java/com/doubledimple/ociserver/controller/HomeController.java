package com.doubledimple.ociserver.controller;

import com.doubledimple.ociserver.utils.DesktopUtils;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * @author doubleDimple
 * @date 2024:11:24日 10:28
 */
@Controller
public class HomeController extends BaseController {

    @GetMapping("/")
    public String home(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return DesktopUtils.isMobileRequest(request) ? "redirect:/m/tenants" : "redirect:/index";
    }

}
