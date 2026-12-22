package dev.prreview.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.account.*;
import dev.prreview.space.SpacePrincipal;
import dev.prreview.storage.DatabaseStore;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.AbstractServletWebServerFactory;
import org.springframework.boot.web.servlet.server.CookieSameSiteSupplier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.*;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.*;
import org.springframework.security.web.access.channel.ChannelProcessingFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.*;
import java.time.*;
import java.util.Map;

@Configuration(proxyBeanMethods=false)
public class AdminSecurity {
    private static final java.util.regex.Pattern WEBHOOK_PATH=java.util.regex.Pattern.compile("/webhook/(?:github|gitlab)(?:/[0-9a-f]{32})?");
    @Bean LoginThrottle loginThrottle(Environment env,ObjectProvider<AccountService> accountProvider) {
        String username=env.getProperty("APP_ADMIN_USERNAME",""),password=env.getProperty("APP_ADMIN_PASSWORD","");
        if(username.isBlank() || password.isBlank())
            throw new IllegalStateException("必须设置管理账号和密码（APP_ADMIN_USERNAME、APP_ADMIN_PASSWORD）");
        var encoder=new BCryptPasswordEncoder();
        String hash=encoder.encode(password);
        AccountService accounts=accountProvider.getIfAvailable();
        // 环境变量里的账号是首个空间的管理员，启用多账号后同时是平台运维账号
        var roles=accounts!=null && accounts.enabled()?AuthorityUtils.createAuthorityList("ROLE_ADMIN","ROLE_OPERATOR"):AuthorityUtils.createAuthorityList("ROLE_ADMIN");
        UserDetailsService users=name->{
            if(username.equalsIgnoreCase(name))return new SpacePrincipal(username,hash,roles,DatabaseStore.FIRST_SPACE);
            var registered=accounts==null?java.util.Optional.<AccountPrincipal>empty():accounts.principal(name);
            return registered.orElseThrow(()->new UsernameNotFoundException("unknown"));
        };
        java.util.function.UnaryOperator<String> accountKey=name->{
            if(username.equalsIgnoreCase(name))return "deployer";
            var registered=accounts==null?java.util.Optional.<dev.prreview.storage.AccountStore.Row>empty():accounts.findByLogin(name);
            return registered.map(row->"account:"+row.id()).orElseGet(()->"unknown:"+name.strip().toLowerCase(java.util.Locale.ROOT));
        };
        var provider=new DaoAuthenticationProvider(users); provider.setPasswordEncoder(encoder);
        // 密码核对通过后才提示停用，否则能借此判断账号是否存在
        provider.setPreAuthenticationChecks(user->{});
        provider.setPostAuthenticationChecks(user->{if(!user.isEnabled())throw new DisabledException("disabled");});
        return new LoginThrottle(provider,accountKey,Clock.systemUTC());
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
    @Bean SecurityFilterChain adminChain(HttpSecurity http,LoginThrottle throttle,ObjectMapper mapper,ObjectProvider<AccountService> accountProvider) throws Exception {
        AccountService accounts=accountProvider.getIfAvailable();
        http.authenticationManager(new ProviderManager(throttle))
            .addFilterBefore(new OncePerRequestFilter(){
                @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
                    String path=requestPath(req);
                    if(!req.isSecure() && !path.equals("/health") && !WEBHOOK_PATH.matcher(path).matches()) {
                        reply(mapper,res,426,ProbeResult.failure("HTTPS_REQUIRED","管理页仅允许 HTTPS")); return;
                    }
                    chain.doFilter(req,res);
                }
            },ChannelProcessingFilter.class)
            .addFilterBefore(new OncePerRequestFilter(){
                @Override protected boolean shouldNotFilter(HttpServletRequest req) { return !requestPath(req).startsWith("/api/"); }
                @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
                    var authentication=SecurityContextHolder.getContext().getAuthentication();
                    if(authentication!=null && authentication.getPrincipal() instanceof AccountPrincipal account) {
                        var current=accounts==null?java.util.Optional.<AccountPrincipal>empty():accounts.refresh(account);
                        if(current.isEmpty()) {
                            SecurityContextHolder.clearContext();
                            var session=req.getSession(false); if(session!=null)session.invalidate();
                        } else {
                            // 只替换本次请求的身份，角色变更不用重新登录就生效
                            var fresh=UsernamePasswordAuthenticationToken.authenticated(current.get(),null,current.get().getAuthorities());
                            fresh.setDetails(authentication.getDetails());
                            var context=SecurityContextHolder.createEmptyContext(); context.setAuthentication(fresh); SecurityContextHolder.setContext(context);
                        }
                        if(current.isPresent() && current.get().mustChangePassword() && requestPath(req).startsWith("/api/admin/")) {
                            reply(mapper,res,403,ProbeResult.failure("PASSWORD_CHANGE_REQUIRED","请先修改临时密码")); return;
                        }
                    }
                    chain.doFilter(req,res);
                }
            },AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(auth->auth
                .requestMatchers(HttpMethod.GET,"/health","/","/login","/index.html","/assets/**","/favicon.svg","/api/auth/csrf","/api/auth/options").permitAll()
                .requestMatchers(HttpMethod.POST,"/webhook/github","/webhook/gitlab","/webhook/github/*","/webhook/gitlab/*","/api/auth/login","/api/auth/register").permitAll()
                .requestMatchers("/api/admin/operator/**").hasRole("OPERATOR")
                .requestMatchers("/api/admin/team/**","/api/admin/team").hasRole("ADMIN")
                // 员工只能读取和开关仓库，新增的写接口默认只对管理员开放
                .requestMatchers(HttpMethod.POST,"/api/admin/github/repositories/connect","/api/admin/gitlab/repositories/connect").hasAnyRole("ADMIN","MEMBER")
                .requestMatchers(HttpMethod.GET,"/api/admin/**").hasAnyRole("ADMIN","MEMBER")
                .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .requestMatchers("/api/auth/session","/api/auth/password","/api/auth/account","/admin","/admin/").authenticated()
                .anyRequest().denyAll())
            .requestCache(cache->cache.disable())
            .csrf(csrf->csrf.ignoringRequestMatchers("/webhook/github","/webhook/gitlab","/webhook/github/*","/webhook/gitlab/*"))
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
                    if(error instanceof DisabledException) { reply(mapper,res,403,ProbeResult.failure("ACCOUNT_DISABLED","账号已停用")); return; }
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
