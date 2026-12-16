async page => {
  const assert = (condition, label) => { if (!condition) throw new Error(label); };
  const checkNoOverflow = async label => assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), label);
  let signedIn = false, modelSaves=0, notices=0;
  const platformSaves = [];
  const model = {baseUrl:'https://model.example.invalid/v1',modelId:'test-model',apiKeySuffix:'mple',configured:true};
  let channel = {method:'NONE',recipient:'',smtp:{host:'',port:587,from:'',username:'',security:'STARTTLS',passwordConfigured:false,configured:false}};
  const startedAt = await page.evaluate(() => new Date(2026, 0, 2, 0, 5, 59).toISOString());
  const reviewTime = '2026-01-02 00:05';
  const record = {id:'local-sample',repository:'example/review-sample',number:12,head:'123456789abcd',status:'SUCCESS',startedAt,durationMs:2100,modelCalls:2,findingCount:1,failure:null};
  await page.unroute('**/api/**');
  await page.route('**/api/**', async route => {
    const path='/api/'+route.request().url().split('/api/').pop().split('?')[0];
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
    const platformPath = path.match(/^\/api\/admin\/(github|gitlab)(.*)$/);
    if (platformPath) {
      const [, platform, action] = platformPath;
      const github = platform === 'github';
      const config = github ? { tokenConfigured: false } : { url:'https://gitlab.example.invalid', tokenConfigured:false };
      const fullName = github ? 'Example/Service' : 'Team/Sub/Service';
      const canonical = (github ? '' : 'gitlab:') + fullName.toLowerCase();
      const repositories = {
        items:[{fullName,canonical,privateRepo:true,enabled:false}],
        connectionId:platform,
        webhookUrl:'https://review.example.invalid/pr/webhook/' + platform,
      };
      if (!action) return json(config);
      if (action === '/repositories') return json({...repositories,items:[]});
      if (action === '/connect') {
        const body = route.request().postDataJSON();
        if (body.token === 'invalid') return json({message:'令牌无效'},400);
        platformSaves.push({platform,body});
        return json({message:'已连接 bot，仅支持手动配置 Webhook',config:{...config,tokenConfigured:true},repositories});
      }
      if (action === '/repositories/connect') {
        const body = route.request().postDataJSON();
        assert(body.repository === fullName && body.connectionId === platform, '仓库与平台不匹配');
        return json({enabled:body.enabled,canonical,webhookStatus:body.enabled ? 'PERMISSION_DENIED' : 'REMOVED',
          message:body.enabled ? '需要手动配置' : '已停用',repositories:body.enabled ? [canonical] : []});
      }
      if (action === '/webhook-secret') return json({secret:'webhook-fixture'});
    }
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
  const recordRow = page.getByRole('row').filter({has:recordButton});
  assert(await recordRow.getByRole('cell',{name:reviewTime,exact:true}).isVisible(),'评审列表时间格式错误');
  await page.screenshot({path:'output/playwright/desktop.png',fullPage:true,animations:'disabled'});
  const accessPanel=page.getByRole('region',{name:'仓库接入'});
  await accessPanel.waitFor({timeout:5000});
  const githubTab=accessPanel.getByRole('tab',{name:'GitHub',exact:true});
  const gitlabTab=accessPanel.getByRole('tab',{name:'GitLab',exact:true});
  const githubPanel=accessPanel.getByRole('tabpanel',{name:'GitHub',exact:true});
  const gitlabPanel=accessPanel.getByRole('tabpanel',{name:'GitLab',exact:true});
  await githubPanel.waitFor();
  assert(await gitlabPanel.isHidden(),'首次进入应显示 GitHub 表单');
  assert(await githubPanel.getByLabel('Webhook Secret').count()===0,'接入不应要求填写 Secret');
  const githubToken = githubPanel.getByLabel('GitHub 令牌');
  const connect = githubPanel.getByRole('button',{name:/^连\s*接$/});
  await githubToken.fill('invalid');
  await connect.click({timeout:3000});
  await githubPanel.getByText('令牌无效').waitFor();
  assert(await githubPanel.getByRole('switch').count()===0,'无效令牌加载了仓库');
  await githubToken.fill('github-fixture');
  await gitlabTab.click();
  const gitlabUrl=gitlabPanel.getByLabel('GitLab 地址');
  assert(await gitlabUrl.inputValue()==='', 'GitLab 地址不应预填');
  assert(await gitlabUrl.getAttribute('placeholder')==='https://gitlab.com', 'GitLab 地址缺少占位提示');
  await gitlabPanel.getByLabel('GitLab 令牌').fill('gitlab-fixture-token');
  assert(await githubPanel.isHidden(),'切换到 GitLab 后仍显示 GitHub 表单');
  await githubTab.click();
  assert(await githubToken.inputValue()==='github-fixture','切换平台丢失令牌草稿');
  await connect.click();
  await githubPanel.getByText(/已连接 bot/).waitFor();
  const repo = githubPanel.getByRole('switch',{name:'启用 Example/Service'});
  await repo.waitFor();
  const search = githubPanel.getByPlaceholder(/搜索/);
  await search.fill('other');
  assert(await repo.count()===0,'搜索未过滤仓库');
  await search.fill('SERVICE');
  await repo.click();
  await githubPanel.getByText('https://review.example.invalid/pr/webhook/github',{exact:true}).waitFor();
  await page.context().grantPermissions(['clipboard-read','clipboard-write']);
  await githubPanel.getByRole('button',{name:'复制地址',exact:true}).click();
  await githubPanel.getByText('地址已复制',{exact:true}).waitFor();
  assert(await page.evaluate(() => navigator.clipboard.readText())==='https://review.example.invalid/pr/webhook/github','复制地址缺少部署前缀');
  await githubPanel.getByRole('button',{name:'复制 Secret',exact:true}).click();
  await githubPanel.getByText('Secret 已复制',{exact:true}).waitFor();
  assert(await page.evaluate(() => navigator.clipboard.readText())==='webhook-fixture','复制内容与保存的 Secret 不一致');
  assert(!(await githubPanel.innerText()).includes('webhook-fixture'),'Secret 出现在页面');
  await page.setViewportSize({width:375,height:812});
  await checkNoOverflow('手动配置在窄屏溢出');
  await githubPanel.screenshot({path:'output/playwright/webhook-manual.png',animations:'disabled'});
  await page.setViewportSize({width:1440,height:1000});
  await repo.click();
  await githubPanel.getByText(/已停用/).waitFor();
  assert(await githubPanel.getByRole('button',{name:'复制 Secret'}).count()===0,'关闭后仍可复制 Secret');
  await gitlabTab.click();
  assert(await gitlabPanel.getByLabel('GitLab 令牌').inputValue()==='gitlab-fixture-token','切换平台丢失 GitLab 草稿');
  await gitlabPanel.getByRole('button',{name:/^连\s*接$/}).click();
  await gitlabPanel.getByRole('switch',{name:'启用 Team/Sub/Service'}).waitFor();
  assert(platformSaves.map(({ platform }) => platform).join(',') === 'github,gitlab', '连接调用了错误的接口');
  assert(platformSaves.every(({body}) => !('webhookSecret' in body)), '连接请求不应携带 Secret');
  assert(platformSaves[1].body.token === 'gitlab-fixture-token', 'GitLab 未提交本平台的令牌');
  assert(platformSaves[1].body.url === '', '留空时不应提交占位地址');
  assert(await gitlabUrl.inputValue()==='', '保存后不应回填 GitLab 地址');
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
  await page.setViewportSize({width:375,height:812});
  await githubTab.click();
  await githubPanel.getByLabel('GitHub 令牌').waitFor();
  await checkNoOverflow('GitHub 工作区横向溢出');
  await gitlabTab.click();
  await gitlabPanel.getByLabel('GitLab 地址').waitFor();
  await checkNoOverflow('GitLab 工作区横向溢出');
  await page.screenshot({path:'output/playwright/mobile.png',fullPage:true,animations:'disabled'});
  await recordButton.click();
  await page.getByText('证据与行号不匹配').waitFor();await page.getByText('分支缺少回归测试。').waitFor();
  const detailTime = details.getByText(reviewTime,{exact:true});
  assert(await detailTime.isVisible(),'评审详情时间格式错误');
  assert(await detailTime.evaluate(element => {
    const range = document.createRange();
    range.selectNodeContents(element);
    return range.getClientRects().length === 1;
  }),'窄屏评审详情时间换行');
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
  return 'PASS 登录／退出、CSRF、平台切换保留草稿并独立保存、模型失败探测、邮件配置与测试、记录详情、375px 无页面溢出';
}
