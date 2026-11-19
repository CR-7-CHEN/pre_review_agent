async page => {
  const assert = (condition, label) => { if (!condition) throw new Error(label); };
  const checkNoOverflow = async label => assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), label);
  let signedIn = false, modelSaves=0, notices=0;
  const model = {baseUrl:'https://model.example.invalid/v1',modelId:'test-model',apiKeySuffix:'mple',configured:true};
  let channel = {method:'NONE',recipient:'',smtp:{host:'',port:587,from:'',username:'',security:'STARTTLS',passwordConfigured:false,configured:false}};
  const record = {id:'local-sample',repository:'example/review-sample',number:12,head:'123456789abcd',status:'SUCCESS',startedAt:'2026-11-16T12:01:00Z',durationMs:2100,modelCalls:2,findingCount:1,failure:null};
  await page.unroute('**/api/**');
  await page.route('**/api/**', async route => {
    const path='/api/'+new URL(route.request().url()).pathname.split('/api/').pop();
    const json=async(data,status=200)=>route.fulfill({status,contentType:'application/json',body:JSON.stringify(data)});
    if(path==='/api/auth/csrf')return json({token:'local-fixture',headerName:'x-csrf-token'});
    if(route.request().method()!=='GET')assert((await route.request().allHeaders())['x-csrf-token']==='local-fixture','CSRF 未发送');
    if(path==='/api/auth/session')return signedIn?json({username:'local-reviewer'}):json({},401);
    if(path==='/api/auth/login'){signedIn=true;return json({ok:true})}
    if(path==='/api/auth/logout'){signedIn=false;return json({ok:true})}
    if(!signedIn)return json({},401);
    if(path==='/api/admin/model/test')return json({ok:false,message:'模型 ID 无效。'});
    if(path==='/api/admin/model'){
      if(route.request().method()==='PUT'){assert(route.request().postDataJSON().apiKey==='','空密钥应保留');modelSaves++}
      return json(model);
    }
    if(path==='/api/admin/notification/test'){notices++;return json({ok:true,message:'测试通知已发送。'})}
    if(path==='/api/admin/notification'){
      if(route.request().method()==='PUT')channel={...channel,method:'EMAIL',recipient:'dev@example.invalid',smtp:{host:'smtp.example.invalid',port:587,from:'sender@example.invalid',username:'fixture',security:'STARTTLS',passwordConfigured:true,configured:true}};
      return json(channel);
    }
    if(path==='/api/admin/github')return json({tokenConfigured:true,tokenSuffix:'wxyz',secretConfigured:true});
    if(path==='/api/admin/repositories')return json({repositories:['example/review-sample']});
    if(path==='/api/admin/reviews')return json({items:[record],total:1,page:1,size:10});
    if(path==='/api/admin/reviews/local-sample')return json({...record,findings:[{rule:'R5',severity:'P1',files:['src/sample.js'],problem:'分支缺少回归测试。'}],discarded:['证据与行号不匹配']});
    throw new Error(path);
  });
  await page.setViewportSize({width:1440,height:1000});
  await page.goto('http://127.0.0.1:5797');
  await page.getByRole('heading',{name:'登录管理台'}).waitFor();
  await page.screenshot({path:'output/playwright/login.png',fullPage:true,animations:'disabled'});
  await page.getByLabel('用户名').fill('local-reviewer');
  await page.getByLabel('密码',{exact:true}).fill('local-fixture');
  await page.getByRole('button',{name:/登\s*录/}).click();
  const recordButton = page.getByRole('button',{name:/example\/review-sample/});
  const details = page.getByRole('dialog',{name:'评审详情'});
  await recordButton.waitFor();
  await page.screenshot({path:'output/playwright/desktop.png',fullPage:true,animations:'disabled'});
  const githubPanel=page.getByRole('region',{name:'GitHub 接入'});
  const generate=githubPanel.getByRole('button',{name:'随机生成'});
  await generate.focus();
  await page.keyboard.press('Enter');
  assert(/^[0-9a-f]{64}$/.test(await githubPanel.getByLabel('Webhook Secret').inputValue()),'无法用键盘随机生成 Secret');
  assert(await page.getByLabel('SMTP 服务器').isEnabled(),'SMTP 首次配置不可用');
  const modelPanel=page.getByRole('region',{name:'模型配置'});
  await modelPanel.getByRole('button',{name:'测试连通'}).click();
  await modelPanel.getByText(/仍可保存当前配置/).waitFor();
  await modelPanel.getByRole('button',{name:'保存设置'}).click();
  await modelPanel.getByText('设置已保存，下次评审生效。',{exact:true}).waitFor();
  assert(modelSaves===1,'测试失败后保存未生效');
  await page.getByLabel('收件邮箱').fill('dev@example.invalid');
  await page.getByLabel('SMTP 服务器').fill('smtp.example.invalid');
  await page.getByLabel('发件邮箱').fill('sender@example.invalid');
  await page.getByLabel('SMTP 账号').fill('fixture');
  await page.getByLabel('密码或授权码',{exact:true}).fill('local-fixture-secret');
  await page.getByRole('button',{name:'发送测试通知'}).click();
  await page.getByText('测试通知已发送。').waitFor(); assert(notices===1,'测试通知未发送');
  const notificationPanel=page.getByRole('region',{name:'通知方式'});
  await notificationPanel.getByRole('button',{name:'保存设置'}).click();
  await notificationPanel.getByText('设置已保存，下次评审生效。',{exact:true}).waitFor();
  assert((await page.getByLabel('密码或授权码',{exact:true}).inputValue())==='','SMTP 密码保存后回显');
  assert(await page.getByRole('radio',{name:/GitHub/}).count()===0,'仍显示 GitHub 通知选项');
  await page.setViewportSize({width:375,height:812}); await checkNoOverflow('工作区横向溢出');
  await page.screenshot({path:'output/playwright/mobile.png',fullPage:true,animations:'disabled'});
  await recordButton.click();
  await page.getByText('证据与行号不匹配').waitFor();await page.getByText('分支缺少回归测试。').waitFor();
  await checkNoOverflow('窄屏详情溢出');
  await page.screenshot({path:'output/playwright/detail-mobile.png',animations:'disabled'});
  await details.getByRole('button',{name:'Close',exact:true}).press('Escape');
  await details.waitFor({state:'hidden'});
  await page.getByRole('button',{name:/^查\s*看$/}).click();
  await page.getByText('分支缺少回归测试。').waitFor();
  await details.getByRole('button',{name:'Close',exact:true}).press('Escape');
  await details.waitFor({state:'hidden'});
  await page.getByRole('button',{name:/退\s*出/}).click();
  await page.getByRole('heading',{name:'登录管理台'}).waitFor();
  assert(!(await page.locator('.workspace').count()),'退出后工作区仍显示');
  await checkNoOverflow('窄屏登录横向溢出');
  return 'PASS 登录／退出、CSRF、保存与失败探测、邮件可配置、测试通知、密钥留空、记录详情、375px 无页面溢出';
}
