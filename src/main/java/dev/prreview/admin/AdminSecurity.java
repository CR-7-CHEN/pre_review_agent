package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.AbstractServletWebServerFactory;
import org.springframework.boot.web.servlet.server.CookieSameSiteSupplier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.*;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.*;
import org.springframework.security.web.access.channel.ChannelProcessingFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.*;
import java.time.*;
import java.util.Map;

@Configuration(proxyBeanMethods=false)
public class AdminSecurity {
    @Bean LoginThrottle loginThrottle(Environment env) {
        String username=env.getProperty("APP_ADMIN_USERNAME",""),password=env.getProperty("APP_ADMIN_PASSWORD","");
        if(username.isBlank() || password.isBlank())
            throw new IllegalStateException("必须设置管理账号和密码（APP_ADMIN_USERNAME、APP_ADMIN_PASSWORD）");
        var encoder=new BCryptPasswordEncoder();
        var users=new InMemoryUserDetailsManager(User.withUsername(username).password(encoder.encode(password)).roles("ADMIN").build());
        var provider=new DaoAuthenticationProvider(users); provider.setPasswordEncoder(encoder);
        return new LoginThrottle(provider,Clock.systemUTC());
    }
    @Bean WebServerFactoryCustomizer<AbstractServletWebServerFactory> secureSession() {
        return factory->{
            factory.getSession().setTimeout(Duration.ofMinutes(30));
            factory.getSession().getCookie().setSecure(true);
            factory.getSession().getCookie().setHttpOnly(true);
            factory.getSession().setTrackingModes(java.util.Set.of(org.springframework.boot.web.servlet.server.Session.SessionTrackingMode.COOKIE));
            factory.addCookieSameSiteSuppliers(CookieSameSiteSupplier.ofStrict().whenHasName("JSESSIONID"));
        };
    }
    @Bean SecurityFilterChain adminChain(HttpSecurity http,LoginThrottle throttle,ObjectMapper mapper) throws Exception {
        http.authenticationManager(new ProviderManager(throttle))
            .addFilterBefore(new OncePerRequestFilter(){
                @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
                    String path=requestPath(req);
                    if(!req.isSecure() && !path.equals("/health") && !path.equals("/webhook/github") && !path.equals("/webhook/gitlab")) {
                        reply(mapper,res,426,ProbeResult.failure("HTTPS_REQUIRED","管理页仅允许 HTTPS")); return;
                    }
                    chain.doFilter(req,res);
                }
            },ChannelProcessingFilter.class)
            .authorizeHttpRequests(auth->auth
                .requestMatchers(HttpMethod.GET,"/health","/","/login","/index.html","/assets/**","/favicon.svg","/api/auth/csrf").permitAll()
                .requestMatchers(HttpMethod.POST,"/webhook/github","/webhook/gitlab","/api/auth/login").permitAll()
                .requestMatchers("/api/auth/session","/admin","/admin/","/api/admin/**").authenticated()
                .anyRequest().denyAll())
            .requestCache(cache->cache.disable())
            .csrf(csrf->csrf.ignoringRequestMatchers("/webhook/github","/webhook/gitlab"))
            .exceptionHandling(errors->errors
                .authenticationEntryPoint((req,res,err)->{
                    String path=requestPath(req);
                    if(path.equals("/admin") || path.equals("/admin/")) { res.sendRedirect(req.getContextPath()+"/login"); return; }
                    reply(mapper,res,401,ProbeResult.failure("UNAUTHENTICATED","请先登录"));
                })
                .accessDeniedHandler((req,res,err)->reply(mapper,res,403,ProbeResult.failure("FORBIDDEN","请求未获授权或安全令牌已过期"))))
            .formLogin(login->login.loginPage("/login").loginProcessingUrl("/api/auth/login")
                .successHandler((req,res,auth)->reply(mapper,res,200,Map.of("ok",true)))
                .failureHandler((req,res,error)->{
                    boolean locked=error instanceof LockedException;
                    reply(mapper,res,locked?429:401,ProbeResult.failure(locked?"LOCKED":"INVALID_CREDENTIALS",locked?"连续登录失败，请稍后再试":"账号或密码错误"));
                }))
            .logout(logout->logout.logoutUrl("/api/auth/logout").invalidateHttpSession(true).deleteCookies("JSESSIONID")
                .logoutSuccessHandler((req,res,auth)->reply(mapper,res,200,Map.of("ok",true))));
        return http.build();
    }
    private static String requestPath(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
    private static void reply(ObjectMapper mapper,HttpServletResponse response,int status,Object body) throws IOException {
        response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8"); mapper.writeValue(response.getOutputStream(),body);
    }
}
