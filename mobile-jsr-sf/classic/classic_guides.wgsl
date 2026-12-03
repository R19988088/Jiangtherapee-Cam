struct GuideParams {
  w:u32, h:u32, n:u32, f:u32,
  gx:u32, gy:u32, ch:u32, ord_idx:u32,
  wb:vec4f, sat_offset:vec4u
};
@group(0) @binding(0) var<uniform> p:GuideParams;
@group(0) @binding(1) var<storage,read> raw:array<u32>;
@group(0) @binding(2) var<storage,read> maps:array<vec2f>;
@group(0) @binding(3) var<storage,read> t:array<i32>;
@group(0) @binding(4) var<storage,read_write> refg:array<vec4f>;
@group(0) @binding(5) var<storage,read_write> cur:array<vec4f>;
@group(0) @binding(6) var<storage,read_write> top:array<vec2u>;
@group(0) @binding(7) var<storage,read_write> mask:array<u32>;
@group(0) @binding(8) var<storage,read_write> stats:array<atomic<u32>>;
var<workgroup> tile:array<vec4f,240>;
var<workgroup> stat_m:atomic<u32>;
var<workgroup> stat_h:atomic<u32>;

fn reflect101(a:vec2i)->vec2u {
  let last=vec2i(i32(p.w)-1,i32(p.h)-1);
  return vec2u(last-abs(last-abs(a)));
}
fn lut(a:u32,g:f32)->f32 {
  return f32(t[u32(clamp(round(f32(a)*(g*.25)),0.,4095.))]);
}
fn feature(c:vec2u)->vec4f {
  let base=(p.f*p.h+c.y)*2u*p.w+c.x;
  let a=raw[base];
  let b=raw[base+p.w];
  let q=vec4u(a&65535u,a>>16u,b&65535u,b>>16u);
  let v=vec4f(lut(q.x,p.wb.x),lut(q.y,p.wb.y),lut(q.z,p.wb.z),lut(q.w,p.wb.w));
  let peak=min(q+p.sat_offset,vec4u(16383u));
  let g_avg=0.5*(v[(p.ch>>4u)&3u]+v[(p.ch>>6u)&3u]);
  return vec4f(
    (v.x+v.y+v.z+v.w)*.25,
    g_avg,
    v[p.ch&3u]-v[(p.ch>>2u)&3u],
    f32(max(max(peak.x,peak.y),max(peak.z,peak.w)))
  );
}

@compute @workgroup_size(16,8)
fn guide(@builtin(global_invocation_id) id:vec3u,@builtin(local_invocation_id) l:vec3u,@builtin(workgroup_id) grp:vec3u){
  for(var k=l.y*16u+l.x;k<240u;k+=128u){
    let loc=vec2i(i32(k%20u),i32(k/20u));
    tile[k]=feature(reflect101(vec2i(grp.xy*vec2u(16u,8u))+loc-2));
  }
  workgroupBarrier();
  if(id.x>=p.w||id.y>=p.h){return;}
  var sum=vec3f(0.);
  for(var j=0u;j<5u;j++){
    for(var i=0u;i<5u;i++){
      sum+=tile[(l.y+j)*20u+l.x+i].xyz*f32(t[4096u+j*5u+i]);
    }
  }
  let k=id.y*p.w+id.x;
  let peak=tile[(l.y+2u)*20u+l.x+2u].w;
  let v=vec4f(sum/256.,peak);
  if(p.f==0u){
    refg[k]=v;
    top[k]=vec2u(0u,u32(peak)<<16u);
  }else{
    cur[k]=v;
  }
}

fn wbm_eval(d:u32)->u32 {
  let q=4130u;
  let a=t[q+1u]-i32(d);
  let v=clamp((8192*a)>>u32(t[q+2u]),0,t[q+3u]);
  let y=(v*t[q+4u])>>2u;
  return u32(clamp(y+t[q+5u],t[q+6u],t[q+7u]));
}

fn motion_flag(d:u32)->u32 {
  let low=t[4144u];
  let span=max(1,t[4145u]-low);
  let reciprocal=(65536/span)&65535;
  let value=((i32(d)-low)*reciprocal)>>8u;
  return u32(clamp((value<<16u)>>16u,0,255));
}

fn at_cur(c:vec2i)->vec4f{
  let q=vec2u(clamp(c,vec2i(0),vec2i(i32(p.w)-1,i32(p.h)-1)));
  return cur[q.y*p.w+q.x];
}
fn at_ref_y(x:u32,y:u32)->f32{
  let cx=min(x,p.w-1u);
  let cy=min(y,p.h-1u);
  return refg[cy*p.w+cx].x;
}
fn shot_sigma(level:f32, channel:u32)->f32{
  let bin=u32(clamp(level/16.,0.,255.));
  return f32(t[4148u+(p.f*256u+bin)*3u+channel])/256.;
}

@compute @workgroup_size(16,8)
fn compare(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=p.w||id.y>=p.h){return;}
  let k=id.y*p.w+id.x;
  let ij=id.xy/16u;
  let u=(vec2f(id.xy%16u)*4.+1.)/64.;
  let mi=(p.f*p.gy+ij.y)*p.gx+ij.x;
  let origin=vec2f(ij*64u);
  let abs00=maps[mi]+origin;
  let abs10=maps[mi+1u]+origin+vec2f(64.,0.);
  let abs01=maps[mi+p.gx]+origin+vec2f(0.,64.);
  let abs11=maps[mi+p.gx+1u]+origin+64.;
  let v=1.-u;
  let xy=abs00*(v.x*v.y)+abs10*(u.x*v.y)+abs01*(v.x*u.y)+abs11*(u.x*u.y);
  let coord=(xy-1.)*.25;
  let b=vec2i(floor(coord));
  let z=fract(coord);
  let a=1.-z;
  let src=at_cur(b)*(a.x*a.y)+at_cur(b+vec2i(1,0))*(z.x*a.y)+at_cur(b+vec2i(0,1))*(a.x*z.y)+at_cur(b+1)*(z.x*z.y);

  let r0=refg[k].xyz;
  let y10=at_ref_y(id.x+1u,id.y);
  let y01=at_ref_y(id.x,id.y+1u);
  let y11=at_ref_y(id.x+1u,id.y+1u);
  let edge_base=max(max(abs(r0.x-y10),abs(r0.x-y01)),abs(r0.x-y11))*1.25;
  let alpha_min=f32(t[4146u])/256.;
  let y_blend=alpha_min*min(r0.x,src.x)+(1.-alpha_min)*r0.x;
  let mod_s=min(1.,y_blend/max(r0.x,1.));
  let edge_cored=max(0.,edge_base*mod_s-f32(t[4140u]));

  let green=(src.y+r0.y)*.5;
  let rb=src.x+r0.x-green;
  let half_chroma=(src.z+r0.z)*.25;
  let red=shot_sigma(rb+half_chroma,0u);
  let greens=shot_sigma(green,1u);
  let blue=shot_sigma(rb-half_chroma,2u);
  let rb_var=red*red+blue*blue;
  let yd=max(0.,abs(src.x-r0.x)-.25*sqrt(rb_var+greens*greens))*(f32(t[4138u])/128.);
  let gd=max(0.,abs(src.y-r0.y)-.5*greens-f32(t[4142u]))*(f32(t[4143u])/128.);
  let cd=max(0.,abs(src.z-r0.z)-sqrt(rb_var))*(f32(t[4139u])/512.);
  let raw_d=max(yd,max(gd,cd));
  let d=u32(clamp(round(raw_d-edge_cored*(f32(t[4141u])/128.)),0.,1023.));



  let old=top[k];
  var d0=old.x&1023u;
  var d1=(old.x>>10u)&1023u;
  var d2=(old.x>>20u)&1023u;
  var d3=old.y&1023u;
  var pk=old.y>>16u;
  var x_in=d;
  if(x_in>d0){let tmp=d0;d0=x_in;x_in=tmp;}
  if(x_in>d1){let tmp=d1;d1=x_in;x_in=tmp;}
  if(x_in>d2){let tmp=d2;d2=x_in;x_in=tmp;}
  if(x_in>d3){d3=x_in;}
  pk=max(pk,u32(round(src.w)));
  top[k]=vec2u(d0|(d1<<10u)|(d2<<20u),d3|(pk<<16u));
}

fn pick_ord(v:vec2u,ord:u32)->u32{
  if(ord==0u){return v.x&1023u;}
  if(ord==1u){return (v.x>>10u)&1023u;}
  if(ord==2u){return (v.x>>20u)&1023u;}
  return v.y&1023u;
}

fn coarse_size()->vec2u {
  return vec2u(max(vec2i(1),(vec2i(i32(p.w),i32(p.h))-4)/4));
}

fn sensor_cell(q:vec2u)->vec2u {
  let last=vec2u(p.w-1u,p.h-1u);
  return select(q,last-q,vec2<bool>((p.ch&1u)!=0u,(p.ch&2u)!=0u));
}

@compute @workgroup_size(16,8)
fn coarse_pool(@builtin(global_invocation_id) id:vec3u){
  let size=coarse_size();
  if(any(id.xy>=size)){return;}
  var flag=0u;
  let last=vec2u(max(vec2i(0),vec2i(i32(p.w),i32(p.h))-4));
  for(var y=4u;y<=8u;y++){
    for(var x=4u;x<=8u;x++){
      let pos=sensor_cell(min(4u*id.xy+vec2u(x,y),last));
      flag=max(flag,motion_flag(pick_ord(top[pos.y*p.w+pos.x],p.ord_idx)));
    }
  }
  cur[id.y*size.x+id.x].x=f32(min(flag,u32(t[4147])));
}

@compute @workgroup_size(16,8)
fn coarse_filter(@builtin(global_invocation_id) id:vec3u){
  let size=coarse_size();
  if(any(id.xy>=size)){return;}
  var sum=0u;
  for(var y=0;y<3;y++){
    for(var x=0;x<3;x++){
      let pos=vec2u(clamp(vec2i(id.xy)+vec2i(x-1,y-1),vec2i(0),vec2i(size)-1));
      sum+=u32(cur[pos.y*size.x+pos.x].x)*u32(t[4121+x+3*y]);
    }
  }
  refg[id.y*size.x+id.x].x=f32((sum+8u)>>4u);
}

fn native_weight(pixel:vec2u)->u32 {
  let size=coarse_size();
  let limit=max(vec2i(0),2*vec2i(i32(p.w),i32(p.h))-22);
  let q=vec2u(clamp(vec2i(pixel)-12,vec2i(0),limit));
  let a=min(q/8u,size-1u);
  let b=min(q/8u+1u,size-1u);
  let f=q%8u;
  let top_off=a.y*size.x;
  let bottom_off=b.y*size.x;
  let left=(u32(refg[top_off+a.x].x)*(8u-f.y)+u32(refg[bottom_off+a.x].x)*f.y+4u)>>3u;
  let right=(u32(refg[top_off+b.x].x)*(8u-f.y)+u32(refg[bottom_off+b.x].x)*f.y+4u)>>3u;
  return wbm_eval((left*(8u-f.x)+right*f.x+4u)>>3u);
}

@compute @workgroup_size(16,8)
fn final_mask(@builtin(global_invocation_id) id:vec3u,@builtin(local_invocation_index) lid:u32){
  if(lid==0u){atomicStore(&stat_m,0u);atomicStore(&stat_h,0u);}
  workgroupBarrier();
  if(id.x<p.w&&id.y<p.h){
    let physical=vec2i(sensor_cell(id.xy));
    var peak=0u;
    for(var y=-1;y<=1;y++){
      for(var x=-1;x<=1;x++){
        let pt=reflect101(physical+vec2i(x,y));
        peak=max(peak,top[pt.y*p.w+pt.x].y>>16u);
      }
    }
    var moving=0u;
    for(var y=0u;y<2u;y++){
      let pt=2u*id.xy+vec2u(0u,y);
      let left=native_weight(pt);
      let right=native_weight(pt+vec2u(1u,0u));
      moving+=u32(left<128u)+u32(right<128u);
      mask[pt.y*p.w+id.x]=left|(right<<16u);
    }
    atomicAdd(&stat_m,moving);
    if(peak>15871u){atomicAdd(&stat_h,1u);}
  }
  workgroupBarrier();
  if(lid==0u){
    atomicAdd(&stats[0],atomicLoad(&stat_m));
    atomicAdd(&stats[1],atomicLoad(&stat_h));
  }
}
