async page => {
  const check = (condition, label) => { if (!condition) throw new Error(label); };
  await page.unroute('**/api/**');
  const submitted = [];
  const blank = {host:'', port:587, from:'', username:'', security:'STARTTLS', passwordConfigured:false, configured:false};
  let stored = {method:'NONE',recipient:'',smtp:blank};
  await page.route('**/api/**', async route => {
    const req=route.request(), path=req.url().split('/api/').pop().split('?')[0], body=()=>req.postDataJSON();
    const json=data=>route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(data)});
    if(path==='auth/session')return json({username:'fixture'});
    if(path==='auth/csrf')return json({token:'fixture',headerName:'X-CSRF-TOKEN'});
    if(path==='admin/reviews')return json({items:[],total:0,page:1,size:10});
    if(path==='admin/github')return json({tokenConfigured:false,tokenSuffix:'',secretConfigured:false});
    if(path==='admin/gitlab')return json({url:'https://gitlab.com',tokenConfigured:false,tokenSuffix:'',secretConfigured:false});
    if (path.endsWith('/repositories')) return json({items: [], truncated: false});
    if(path==='admin/model')return json({baseUrl:'',modelId:'',apiKeySuffix:'',configured:false});
    if(path==='admin/notification/test'){submitted.push({mode:'test',...body()});return json({ok:false,code:'SMTP_FAILURE',message:'测试服务器拒绝连接。'});}
    if(path==='admin/notification'){
      if(req.method()==='PUT'){
        const b=body();submitted.push({mode:'save',...b});
        const {password,clearPassword,...fields}=b.smtp;
        stored={...stored,method:b.method,recipient:b.recipient,smtp:{...fields,configured:true,passwordConfigured:!clearPassword&&(!!password||stored.smtp.passwordConfigured)}};
      }
      return json(stored);
    }
    throw new Error(path);
  });
  await page.setViewportSize({width:1440,height:1000});
  await page.goto('http://127.0.0.1:5797');
  const form=page.locator('form').filter({has:page.getByLabel('收件邮箱')});
  const input=name=>form.getByLabel(name,{exact:true});
  const port=input('端口'), secret=input('密码或授权码');
  await input('收件邮箱').fill('recipient@example.invalid');
  await input('SMTP 服务器').fill('smtp.example.invalid');
  check(await port.inputValue()==='587','新配置默认端口不是 587');
  await port.fill('2525');
  await form.getByRole('radio',{name:'TLS',exact:true}).check();
  check(await port.inputValue()==='2525','选择 TLS 覆盖了自定义端口');
  await input('发件邮箱').fill('sender@example.invalid');
  await input('SMTP 账号').fill('fixture-user');
  await secret.fill('fixture-only');
  check(await secret.getAttribute('type')==='password','密码未遮盖');
  await form.getByRole('button',{name:'发送测试通知'}).click();
  await form.getByText(/仍可保存当前配置/).waitFor();
  check(stored.method==='NONE','测试修改了已保存通知');
  const payload=submitted.at(-1);
  check(payload.mode==='test'&&payload.recipient==='recipient@example.invalid'&&payload.smtp.port===2525&&payload.smtp.security==='TLS'&&payload.smtp.host==='smtp.example.invalid'&&payload.smtp.from==='sender@example.invalid'&&payload.smtp.username==='fixture-user'&&payload.smtp.password==='fixture-only','未保存表单未完整进入测试请求');
  await form.getByRole('button',{name:'保存设置'}).click();
  await form.getByText('设置已保存，下次评审生效。').waitFor();
  check(stored.smtp.passwordConfigured && await secret.inputValue()==='','保存后密码仍显示');
  check(await form.getByRole('checkbox',{name:/清除已保存的 SMTP 密码/}).isVisible(),'缺少显式密码清除选项');
  await form.getByRole('button',{name:'发送测试通知'}).click();
  await form.getByText(/仍可保存当前配置/).waitFor();
  check(submitted.at(-1).smtp.password===''&&!submitted.at(-1).smtp.clearPassword,'留空未保留已保存密码');
  await page.screenshot({path:'output/playwright/smtp-desktop.png',fullPage:true,animations:'disabled'});
  await page.setViewportSize({width:375,height:812});
  check(await page.evaluate(()=>document.documentElement.scrollWidth===window.innerWidth),'375px SMTP 表单横向溢出');
  await form.scrollIntoViewIfNeeded();
  await page.screenshot({path:'output/playwright/smtp-mobile.png',fullPage:true,animations:'disabled'});
  await form.getByRole('checkbox',{name:/清除已保存的 SMTP 密码/}).check();
  check(await secret.isDisabled(),'清除与输入新密码不应同时出现');
  await input('SMTP 账号').fill('');
  await form.getByRole('button',{name:'保存设置'}).click();
  await form.getByText('设置已保存，下次评审生效。').waitFor();
  check(!stored.smtp.passwordConfigured&&submitted.at(-1).smtp.clearPassword&&submitted.at(-1).smtp.username==='','无认证 SMTP 配置或密码清除未保存');
  return 'PASS SMTP 首次可配置、自定义端口与 TLS、未保存测试、失败后保存、密码不回显/保留/清除、匿名 SMTP、375px 布局';
}
