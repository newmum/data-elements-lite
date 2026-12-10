/** Pure URL rules shared by report return, platform home/login and the iframe bridge. */
const credentialKey=/^(?:token|access[_-]?token|refresh[_-]?token|id[_-]?token|authorization|password|secret|credential|ticket|authCode|code)$/i;

export function withoutNavigationCredentials(params:URLSearchParams):URLSearchParams{
  for(const key of [...params.keys()])if(credentialKey.test(key))params.delete(key);
  return params;
}

/** index.html and a directory entry belong to the same deployed hash-router app. */
export function appDocumentPath(pathname:string):string{
  return pathname.replace(/\/index\.html$/i,'/').replace(/\/+$/,'')||'/';
}

export function sourcePlatformBaseUrl(currentHref:string,configured?:string,development=false):URL{
  const fallback=development?'http://localhost:3000/#/':'/#/';
  const portal=new URL(configured?.trim()||fallback,currentHref);
  if(!['http:','https:'].includes(portal.protocol)||portal.username||portal.password)throw new Error('源数据管理平台地址必须是有效的 HTTP 或 HTTPS 应用地址');
  return portal;
}

export function sourcePlatformHomeUrl(portalHref:string):string{
  const portal=new URL(portalHref);portal.search='';portal.hash='/';return portal.href;
}

export function sourcePlatformLoginUrl(currentHref:string,portalHref:string):string{
  const portal=new URL(portalHref),destination=new URL(currentHref);
  destination.search=withoutNavigationCredentials(destination.searchParams).toString();
  const hash=destination.hash.slice(1),queryStart=hash.indexOf('?');
  if(queryStart>=0){
    const query=withoutNavigationCredentials(new URLSearchParams(hash.slice(queryStart+1))).toString();
    destination.hash=hash.slice(0,queryStart)+(query?'?'+query:'');
  }
  portal.search='';portal.hash='/login?'+new URLSearchParams({redirect:destination.href});return portal.href;
}

/** A login return stays in this hash-router app, even behind a deployment prefix. */
export function haitongLoginReturn(currentHref:string,requested?:string|null):string{
  const current=new URL(currentHref);
  const fallback=new URL(current.href);fallback.search='';fallback.hash='/development/nifi-flows';
  if(!requested)return fallback.href;
  try{
    const target=new URL(requested,current);
    if(target.origin!==current.origin||target.username||target.password||appDocumentPath(target.pathname)!==appDocumentPath(current.pathname))return fallback.href;
    const route=target.hash.slice(1).split('?')[0];
    if(!route.startsWith('/')||route.startsWith('//')||route==='/login')return fallback.href;
    target.search=withoutNavigationCredentials(target.searchParams).toString();
    const [pathname,query='']=target.hash.slice(1).split('?');
    const safe=withoutNavigationCredentials(new URLSearchParams(query)).toString();
    target.hash=pathname+(safe?'?'+safe:'');
    return target.href;
  }catch{return fallback.href;}
}

export function haitongLoginUrl(currentHref:string):string{
  const login=new URL(currentHref);login.search='';
  login.hash='/login?'+new URLSearchParams({redirect:haitongLoginReturn(currentHref,currentHref)});
  return login.href;
}
