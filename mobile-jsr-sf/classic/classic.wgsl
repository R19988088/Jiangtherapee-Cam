struct Par {
  w:u32, h:u32, n:u32, flags:u32,
  gx:u32, gy:u32, first:u32, rows:u32,
  start:u32, count:u32, lut_limit:f32, cfa_info:u32,
  span_r:f32, span_g:f32, span_b:f32, pad0:f32,
  black:vec4f, output_gain:vec4f
};
@group(0) @binding(0) var<uniform> p:Par;
@group(0) @binding(1) var<storage,read> raw:array<u32>;
@group(0) @binding(2) var<storage,read> maps:array<vec2f>;
@group(0) @binding(3) var<storage,read> masks:array<u32>;
@group(0) @binding(4) var<storage,read> table:array<i32>;
@group(0) @binding(5) var<storage,read_write> buf_a:array<vec4f>;
@group(0) @binding(6) var<storage,read_write> buf_b:array<vec4f>;
@group(0) @binding(7) var<storage,read_write> buf_bs:array<vec4f>;
@group(0) @binding(8) var<storage,read_write> buf_cent_rg:array<vec4f>;
@group(0) @binding(9) var<storage,read_write> buf_cent_ba:array<vec4f>;
@group(0) @binding(10) var<storage,read_write> result:array<u32>;

fn pick16(pair:u32,i:u32)->u32 { return (pair>>((i&1u)*16u))&65535u; }
fn raw_at(f:u32,y:i32,x:i32)->f32 {
  let cy=u32(clamp(y,0,i32(p.h)-1));
  let cx=u32(clamp(x,0,i32(p.w)-1));
  let i=(f*p.h+cy)*p.w+cx;
  return f32(pick16(raw[i>>1u],i));
}
fn g_at_1x(ry:i32,rx:i32)->f32 {
  let ym1=select(min(1,i32(p.h)-1),ry-1,ry>0);
  let yp1=select(max(0,i32(p.h)-2),ry+1,ry+1<i32(p.h));
  let xm1=select(min(1,i32(p.w)-1),rx-1,rx>0);
  let xp1=select(max(0,i32(p.w)-2),rx+1,rx+1<i32(p.w));
  return 0.25*(raw_at(0u,ym1,rx)+raw_at(0u,yp1,rx)+raw_at(0u,ry,xm1)+raw_at(0u,ry,xp1));
}

fn sample_g_quincunx(hx:f32,hy:f32,g_parity:i32)->f32 {
  let sh=2.0*f32(g_parity);
  let uq=(hx+hy-sh)*0.25;
  let vq=(hx-hy+sh)*0.25;
  let iu=i32(floor(uq));
  let iv=i32(floor(vq));
  let fu=uq-f32(iu);
  let fv=vq-f32(iv);
  let wi=i32(p.w);
  let hi=i32(p.h);
  var acc=0.0;
  for(var dv=0;dv<2;dv++){
    let wv=select(1.0-fv,fv,dv==1);
    let vv=iv+dv;
    for(var du=0;du<2;du++){
      let wu=select(1.0-fu,fu,du==1);
      let uu=iu+du;
      var x1=uu+vv;
      var y1=uu-vv+g_parity;
      if(x1<0){x1=x1&1;}
      else if(x1>=wi){x1=(wi-2)+(x1&1);if(x1>=wi){x1-=2;}}
      if(y1<0){y1=y1&1;}
      else if(y1>=hi){y1=(hi-2)+(y1&1);if(y1>=hi){y1-=2;}}
      if(((x1+y1)&1)!=g_parity){x1=select(x1-1,x1+1,x1+1<wi);}
      acc+=(wu*wv)*raw_at(0u,y1,x1);
    }
  }
  return acc;
}

fn tca_shift_2x(sx:f32,sy:f32,is_blue:bool)->vec2f {
  let cx0=f32(p.w-1u);
  let cy0=f32(p.h-1u);
  let dx=sx-cx0;
  let dy=sy-cy0;
  let rmax2=max(cx0*cx0+cy0*cy0,1.0);
  let r2=min((dx*dx+dy*dy)/rmax2,1.25);
  let base=select(312u,315u,is_blue);
  let k0=bitcast<f32>(table[base]);
  let k1=bitcast<f32>(table[base+1u]);
  let k2=bitcast<f32>(table[base+2u]);
  let s=k0+r2*(k1+r2*k2);
  return vec2f(s*dx,s*dy);
}

fn sample_chroma_diff_bs(hx:f32,hy:f32,dc:vec2f,cpy:i32,cpx:i32,g_parity:i32)->f32 {
  let nw=i32(p.w/2u);
  let nh=i32(p.h/2u);
  let cx=clamp((hx+dc.x-2.0*f32(cpx))*0.25,0.0,f32(nw-1));
  let cy=clamp((hy+dc.y-2.0*f32(cpy))*0.25,0.0,f32(nh-1));
  let ix=i32(floor(cx));
  let iy=i32(floor(cy));
  let fx=cx-f32(ix);
  let fy=cy-f32(iy);
  let ix1=min(ix+1,nw-1);
  let iy1=min(iy+1,nh-1);
  let ry0=2*iy+cpy;
  let ry1=2*iy1+cpy;
  let rx0=2*ix+cpx;
  let rx1=2*ix1+cpx;
  let shifted=(dc.x!=0.0)||(dc.y!=0.0);
  let g00=select(g_at_1x(ry0,rx0),sample_g_quincunx(2.0*f32(rx0)-dc.x,2.0*f32(ry0)-dc.y,g_parity),shifted);
  let g10=select(g_at_1x(ry0,rx1),sample_g_quincunx(2.0*f32(rx1)-dc.x,2.0*f32(ry0)-dc.y,g_parity),shifted);
  let g01=select(g_at_1x(ry1,rx0),sample_g_quincunx(2.0*f32(rx0)-dc.x,2.0*f32(ry1)-dc.y,g_parity),shifted);
  let g11=select(g_at_1x(ry1,rx1),sample_g_quincunx(2.0*f32(rx1)-dc.x,2.0*f32(ry1)-dc.y,g_parity),shifted);
  let d00=raw_at(0u,ry0,rx0)-g00;
  let d10=raw_at(0u,ry0,rx1)-g10;
  let d01=raw_at(0u,ry1,rx0)-g01;
  let d11=raw_at(0u,ry1,rx1)-g11;
  return mix(mix(d00,d10,fx),mix(d01,d11,fx),fy);
}

fn projection_axis_weight(distance:f32)->u32 {
  let position=min(u32(distance*256.0),65535u);
  let index=position>>8u;
  let upper=u32(table[index]);
  let lower=u32(table[min(index+1u,255u)]);
  return upper-(((upper-lower)*(position&255u))>>8u);
}

fn projection_weight(horizontal:u32,vertical:u32)->u32 {
  return (horizontal*vertical+16384u)>>15u;
}


@compute @workgroup_size(16,8)
fn pass1_project(@builtin(global_invocation_id) id:vec3u){
  let W2=2u*p.w;
  if(id.x>=W2||id.y>=p.rows){return;}
  let X=id.x;
  let Y=id.y+p.first;
  let idx_out=id.y*W2+X;

  let hx=f32(X)-0.5;
  let hy=f32(Y)-0.5;
  let hx_cl=max(0.0,hx);
  let hy_cl=max(0.0,hy);

  let r_idx=i32(p.cfa_info&3u);
  let b_idx=i32((p.cfa_info>>2u)&3u);
  let g_parity=i32((p.cfa_info>>4u)&1u);
  let r_py=r_idx>>1; let r_px=r_idx&1;
  let b_py=b_idx>>1; let b_px=b_idx&1;

  let dr0=tca_shift_2x(hx,hy,false);
  let db0=tca_shift_2x(hx,hy,true);
  let g_bs=clamp(sample_g_quincunx(hx,hy,g_parity),0.0,p.span_g);
  let r_bs=clamp(g_bs+sample_chroma_diff_bs(hx,hy,dr0,r_py,r_px,g_parity),0.0,p.span_r);
  let b_bs=clamp(g_bs+sample_chroma_diff_bs(hx,hy,db0,b_py,b_px,g_parity),0.0,p.span_b);

  let pk=max(r_bs/max(p.span_r,1.0),max(g_bs/max(p.span_g,1.0),b_bs/max(p.span_b,1.0)));
  let hl_gain=clamp((1.0-pk)*32.0,0.0,1.0);
  buf_bs[idx_out]=vec4f(r_bs,g_bs,b_bs,hl_gain);

  let cx0=select(i32(X),i32(W2)-1-i32(X),(p.cfa_info&1u)!=0u);
  let cy0=select(i32(Y),i32(2u*p.h)-1-i32(Y),(p.cfa_info&2u)!=0u);
  var alpha=1.0;
  if(p.flags!=0u){
    let q=vec2u(max(vec2i(0),vec2i(cx0,cy0)/2-2));
    alpha=f32(pick16(masks[(q.y*p.w+q.x)/2u],q.x))/256.;
  }
  if(table[340]!=0 && cx0>=16 && cx0<64*table[341]-4 && cy0>=14 && cy0<64*table[342]-2 && id.y>=3u && id.y+3u<p.rows){
    buf_a[idx_out]=vec4f(0.,0.,0.,7.);
    buf_cent_rg[idx_out]=vec4f(0.);
    buf_cent_ba[idx_out]=vec4f(0.,0.,alpha,7.);
    return;
  }

  let gx_f=hx_cl/64.0;
  let gy_f=hy_cl/64.0;
  let ix_m=min(u32(gx_f),p.gx-2u);
  let iy_m=min(u32(gy_f),p.gy-2u);
  let mu=vec2f(gx_f-f32(ix_m),gy_f-f32(iy_m));

  var num_r=0.0; var den_r=0.0; var dx_r=0.0; var dy_r=0.0;
  var num_g=0.0; var den_g=0.0; var dx_g=0.0; var dy_g=0.0;
  var num_b=0.0; var den_b=0.0; var dx_b=0.0; var dy_b=0.0;

  let hi_i=i32(p.h);
  let wi_i=i32(p.w);

  for(var f=0u;f<p.n;f++){
    if(table[352u+f]==0){continue;}
    let mi=(f*p.gy+iy_m)*p.gx+ix_m;
    let dd=mix(mix(maps[mi],maps[mi+1u],mu.x),mix(maps[mi+p.gx],maps[mi+p.gx+1u],mu.x),mu.y);
    let sx=hx+dd.x;
    let sy=hy+dd.y;
    let dr=tca_shift_2x(sx,sy,false);
    let db=tca_shift_2x(sx,sy,true);

    for(var ph=0;ph<4;ph++){
      let channel=select(select(1u,2u,ph==b_idx),0u,ph==r_idx);
      let pedestal=f32(table[320u+channel]);
      let scale=bitcast<f32>(table[329u+channel]);
      let py=ph>>1;
      let px=ph&1;
      var sx_p=sx;
      var sy_p=sy;
      if(ph==r_idx&&(dr.x!=0.0||dr.y!=0.0)){
        sx_p=clamp(sx_p+dr.x,0.0,f32(2u*p.w-2u));
        sy_p=clamp(sy_p+dr.y,0.0,f32(2u*p.h-2u));
      }else if(ph==b_idx&&(db.x!=0.0||db.y!=0.0)){
        sx_p=clamp(sx_p+db.x,0.0,f32(2u*p.w-2u));
        sy_p=clamp(sy_p+db.y,0.0,f32(2u*p.h-2u));
      }
      let cx=(sx_p-2.0*f32(px))*0.25;
      let cy=(sy_p-2.0*f32(py))*0.25;
      let icx=i32(floor(cx));
      let icy=i32(floor(cy));
      for(var ky=icy-1;ky<=icy+2;ky++){
        let ry_s=2*ky+py;
        if(ry_s<0||ry_s>=hi_i){continue;}
        let ady=abs(cy-f32(ky))*128.0;
        if(ady>=p.lut_limit){continue;}
        let wy=projection_axis_weight(ady);
        if(wy==0u){continue;}
        let off_y=4.0*(f32(ky)-cy);
        for(var kx=icx-1;kx<=icx+2;kx++){
          let rx_s=2*kx+px;
          if(rx_s<0||rx_s>=wi_i){continue;}
          let adx=abs(cx-f32(kx))*128.0;
          if(adx>=p.lut_limit){continue;}
          let wx=projection_axis_weight(adx);
          let k_q15=f32(projection_weight(wx,wy));
          if(k_q15<=0.0){continue;}
          let val=clamp(floor((raw_at(f,ry_s,rx_s)*scale+pedestal)*0.25),0.0,4095.0);
          let off_x=4.0*(f32(kx)-cx);
          if(ph==r_idx){
            num_r+=k_q15*val; den_r+=k_q15; dx_r+=k_q15*off_x; dy_r+=k_q15*off_y;
          }else if(ph==b_idx){
            num_b+=k_q15*val; den_b+=k_q15; dx_b+=k_q15*off_x; dy_b+=k_q15*off_y;
          }else{
            num_g+=k_q15*val; den_g+=k_q15; dx_g+=k_q15*off_x; dy_g+=k_q15*off_y;
          }
        }
      }
    }
  }

  var ok_bits=0u;
  var r_val=0.0; var ux_r=0.0; var uy_r=0.0;
  var g_val=0.0; var ux_g=0.0; var uy_g=0.0;
  var b_val=0.0; var ux_b=0.0; var uy_b=0.0;
  if(den_r>0.0){r_val=num_r/den_r; ux_r=dx_r/den_r; uy_r=dy_r/den_r; ok_bits|=1u;}
  if(den_g>0.0){g_val=num_g/den_g; ux_g=dx_g/den_g; uy_g=dy_g/den_g; ok_bits|=2u;}
  if(den_b>0.0){b_val=num_b/den_b; ux_b=dx_b/den_b; uy_b=dy_b/den_b; ok_bits|=4u;}

  let ob=vec3f(f32(table[320]),f32(table[321]),f32(table[322]));
  let scales=vec3f(bitcast<f32>(table[329]),bitcast<f32>(table[330]),bitcast<f32>(table[331]));
  buf_a[idx_out]=vec4f((4.0*vec3f(r_val,g_val,b_val)-ob)/scales,f32(ok_bits));
  buf_cent_rg[idx_out]=vec4f(ux_r,uy_r,ux_g,uy_g);
  buf_cent_ba[idx_out]=vec4f(ux_b,uy_b,alpha,f32(ok_bits));
}

fn stripe_idx(x:i32,y:i32)->u32 {
  let cx=u32(clamp(x,0,i32(2u*p.w)-1));
  let cy=u32(clamp(y,0,i32(p.rows)-1));
  return cy*(2u*p.w)+cx;
}

fn get_u(c:u32,idx:u32)->vec2f {
  if(c==0u){return buf_cent_rg[idx].xy;}
  if(c==1u){return buf_cent_rg[idx].zw;}
  return buf_cent_ba[idx].xy;
}


@compute @workgroup_size(16,8)
fn pass2_recenter(@builtin(global_invocation_id) id:vec3u){
  let W2=2u*p.w;
  if(id.x>=W2||id.y>=p.rows){return;}
  let x=i32(id.x);
  let y=i32(id.y);
  let idx0=id.y*W2+id.x;
  let v0=buf_a[idx0];
  let ok0=u32(v0.w+0.5);
  let bs0=buf_bs[idx0];
  var out_rgb=vec3f(0.0);

  for(var c=0u;c<3u;c++){
    let bit=1u<<c;
    if((ok0&bit)==0u){
      var s=0.0; var sw=0.0;
      for(var dy=-2;dy<=2;dy++){
        for(var dx=-2;dx<=2;dx++){
          let ni=stripe_idx(x+dx,y+dy);
          let nv=buf_a[ni];
          if((u32(nv.w+0.5)&bit)!=0u){
            let ww=1.0/f32(1+dy*dy+dx*dx);
            s+=ww*nv[c];
            sw+=ww;
          }
        }
      }
      out_rgb[c]=select(bs0[c],s/max(sw,1e-6),sw>0.0);
    }else{
      let uv=get_u(c,idx0);
      let u=uv.x; let v=uv.y;
      let nx=clamp(select(x+1,x-1,u>0.0),0,i32(W2)-1);
      let ny=clamp(select(y+1,y-1,v>0.0),0,i32(p.rows)-1);
      let nix=u32(y)*W2+u32(nx);
      let niy=u32(ny)*W2+u32(x);
      var rx=0.0;
      if((u32(buf_a[nix].w+0.5)&bit)!=0u){
        let un=get_u(c,nix).x;
        let du=max(0.5,select(1.0-u+un,1.0+u-un,u>0.0));
        rx=abs(u)/du;
      }
      var ry=0.0;
      if((u32(buf_a[niy].w+0.5)&bit)!=0u){
        let vn=get_u(c,niy).y;
        let dv=max(0.5,select(1.0-v+vn,1.0+v-vn,v>0.0));
        ry=abs(v)/dv;
      }
      let inv=1.0/(1.0+rx+ry);
      out_rgb[c]=inv*v0[c]+(rx*inv)*buf_a[nix][c]+(ry*inv)*buf_a[niy][c];
    }
  }
  buf_b[idx0]=vec4f(out_rgb,buf_cent_ba[idx0].z);
}


fn canonical_xy(q:vec2i,size:vec2i)->vec2i {
  let red=p.cfa_info&3u;
  return select(q,size-1-q,vec2<bool>((red&1u)!=0u,(red&2u)!=0u));
}

@compute @workgroup_size(16,8)
fn pass_motion_filter(@builtin(global_invocation_id) id:vec3u){
  let W2=2u*p.w;
  if(id.x>=W2||id.y>=p.rows){return;}
  let x=i32(id.x);
  let y=i32(id.y);
  let kw=array<f32,4>(1.0,3.0,3.0,1.0);
  var acc_bs=vec3f(0.0);
  for(var j=0;j<4;j++){
    let wj=kw[j];
    let yy=y+j-1;
    for(var i=0;i<4;i++){
      let ww=wj*kw[i];
      let ni=stripe_idx(x+i-1,yy);
      acc_bs+=ww*buf_bs[ni].xyz;
    }
  }
  let idx0=id.y*W2+id.x;
  buf_a[idx0]=vec4f(acc_bs*(1.0/64.0),buf_bs[idx0].w);

}

fn core_4b000(val:f32,gain:i32,shift:u32,core_th:i32,lo:i32,hi:i32)->f32 {
  let x=floor(val*(f32(gain)/f32(1u<<shift)));
  let y=sign(x)*max(abs(x)-f32(core_th),0.0);
  return clamp(y,f32(lo),f32(hi));
}

fn phase_core(sample:f32,offset:u32)->f32 {
  let scaled=(((i32(sample)*table[offset])>>7u)<<16u)>>16u;
  let value=sign(scaled)*max(abs(scaled)-table[offset+1u],0);
  return f32(clamp(value,table[offset+2u],table[offset+3u]));
}

fn colour_delta(pix:vec3f, ratios:vec2f)->vec2f{
  return floor(pix.xz+.5)-clamp(floor(floor(pix.y+.5)*ratios),vec2f(0.),vec2f(p.span_r,p.span_b));
}

fn cored_candidate(value:vec2f,base:vec2f,threshold:f32)->vec2f{
  let d=value-base;
  return base+sign(d)*min(abs(d),2.0*max(abs(d)-threshold,vec2f(0.0)));
}

fn blend_chroma_candidates(a:vec2i,b:vec2i)->vec2i{
  let first=abs(a)<abs(b);
  let small=select(b,a,first);
  let large=select(a,b,first);
  let m=abs(small);
  let weighted=((4095-m)*small+(m+1)*large)>>vec2u(12u);
  return (weighted<<vec2u(16u))>>vec2u(16u);
}


@compute @workgroup_size(16,8)
fn pass_motion_colour(@builtin(global_invocation_id) id:vec3u){
  let W2=2u*p.w;
  if(id.x>=W2||id.y>=p.rows){return;}
  let x=i32(id.x);
  let y=i32(id.y);
  let idx0=id.y*W2+id.x;
  let kw=array<f32,3>(1.0,2.0,1.0);
  let ratios=vec2f(f32(table[304]),f32(table[305]))/256.0;
  var base=vec2f(0.0);
  var horiz=vec2f(0.0);
  var vert=vec2f(0.0);

  for(var dy=-1;dy<=1;dy++){
    let wy=kw[dy+1];
    for(var dx=-1;dx<=1;dx++){
      let ww=wy*kw[dx+1]*(1.0/16.0);
      let s=buf_a[stripe_idx(x+dx,y+dy)].xyz;
      let delta=colour_delta(s,ratios);
      base+=ww*delta;
      if(dy==0){horiz+=kw[dx+1]*0.25*delta;}
      if(dx==0){vert+=wy*0.25*delta;}


    }
  }
  let center_sr=buf_a[idx0];
  let g_sr=clamp(center_sr.y,0.0,p.span_g);
  let th_colour=f32(table[306])/f32(1u<<u32(table[307]));
  base=floor(base+.5);
  let a=vec2i(cored_candidate(floor(horiz+.5),base,th_colour));
  let b=vec2i(cored_candidate(floor(vert+.5),base,th_colour));
  let chroma=vec2f(blend_chroma_candidates(a,b));
  let spans_rb=vec2f(p.span_r,p.span_b);
  let rb=clamp(min(floor(floor(g_sr+.5)*ratios),spans_rb)+chroma,vec2f(0.0),spans_rb);
  buf_cent_rg[idx0]=vec4f(rb.x,g_sr,rb.y,center_sr.w);
}

fn motion_window()->vec2i {
  let y=i32(p.first/2u);
  let h=i32(p.rows/2u);
  let first=select(y,i32(p.h)-y-h,(p.cfa_info&2u)!=0u);
  return vec2i(max(first-14,0),min(first+h+14,i32(p.h)));
}

fn native_position(id:vec3u)->vec2i {
  return vec2i(id.xy)+vec2i(0,motion_window().x);
}

fn in_motion_band(q:vec2i)->bool {
  return q.x<i32(p.w)&&q.y<motion_window().y;
}

fn motion_index(q:vec2i)->u32 {
  let band=motion_window();
  let at=clamp(q,vec2i(0,band.x),vec2i(i32(p.w)-1,band.y-1));
  return 2u*(u32(at.y-band.x)*p.w+u32(at.x));
}

fn signed16(value:i32)->i32 { return (value<<16u)>>16u; }

fn motion_source(q:vec2i,c:u32)->i32 {
  if(table[301]>0){
    let i=u32(q.y-motion_window().x)*p.w+u32(q.x);
    return i32(pick16(u32(table[u32(table[301])+(i>>1u)]),i));
  }
  let xy=canonical_xy(q,vec2i(vec2u(p.w,p.h)));
  let v=raw_at(0u,xy.y,xy.x)*bitcast<f32>(table[329u+c])+f32(table[320u+c]);
  return (i32(floor(v*4.+.5))>>4u)<<2u;
}

@compute @workgroup_size(16,8)
fn motion_sites(@builtin(global_invocation_id) id:vec3u){
  let q=native_position(id);
  if(!in_motion_band(q)){return;}
  let c=u32((q.x&1)+(q.y&1));
  var value=motion_source(q,c);
  if(value>table[332]){
    let a=q&vec2i(-2);
    let green=max(motion_source(a+vec2i(1,0),1u),motion_source(a+vec2i(0,1),1u));
    let red=(motion_source(a,0u)-table[320])*table[323]>>8u;
    let blue=(motion_source(a+vec2i(1),2u)-table[322])*table[325]>>8u;
    let peak=max(max(red,blue),(green-table[321])*table[324]>>8u);
    value=clamp((peak*table[326u+c]>>11u)+table[320u+c],table[332],table[333]);
  }
  buf_a[motion_index(q)].x=f32(value);
}

fn site_at(q:vec2i)->i32 {return i32(buf_a[motion_index(q)].x);}

@compute @workgroup_size(16,8)
fn motion_smooth(@builtin(global_invocation_id) id:vec3u){
  let q=native_position(id);
  if(!in_motion_band(q)){return;}
  var ring=0u;
  var disk=0u;
  for(var j=-3;j<=3;j++){
    for(var i=-3;i<=3;i++){
      let v=u32(site_at(q+2*vec2i(i,j)));
      if(abs(i)==3||abs(j)==3){ring+=v;}else{disk+=v;}
    }
  }
  let alpha=u32(table[278]);
  let value=(((ring*2730u)>>16u)*alpha+((disk*2621u)>>16u)*(8u-alpha))>>3u;
  buf_bs[motion_index(q)+1u].x=f32(value);
}

fn green_centre(q:vec2i)->i32 {
  let center=site_at(q);
  if(((q.x^q.y)&1)!=0){return center;}
  let ex=vec2i(1,0);
  let ey=vec2i(0,1);
  let hh=abs((min(site_at(q-2*ex),16383)+min(site_at(q+2*ex),16383)-2*min(center,16383)+1)>>1u);
  let vv=abs((min(site_at(q-2*ey),16383)+min(site_at(q+2*ey),16383)-2*min(center,16383)+1)>>1u);
  let hx=site_at(q-ex)+site_at(q+ex);
  let vy=site_at(q-ey)+site_at(q+ey);
  return select(select((hx+vy+2)>>2u,(vy+1)>>1u,hh>vv),(hx+1)>>1u,hh<vv);
}

fn colour_candidate(delta:i32,base:i32,threshold:i32)->i32 {
  let err=signed16(delta-base);
  return signed16(base+sign(err)*min(abs(err),2*max(abs(err)-threshold,0)));
}

fn reference_chroma(original:vec4i,filtered:vec4i,index:u32,ratio:i32)->i32 {
  let g=clamp(original.yz*ratio>>vec2u(8u),vec2i(0),vec2i(16383));
  let sg=clamp(filtered.yz*ratio>>vec2u(8u),vec2i(0),vec2i(16383));
  let threshold=abs(g.x-g.y)*table[279]>>5u;
  let delta=signed16(original[index]-((g.x+g.y)>>1u));
  let u=colour_candidate(delta,signed16(filtered[index]-sg.x),threshold);
  let v=colour_candidate(delta,signed16(filtered[index]-sg.y),threshold);
  let small=select(v,u,abs(u)<abs(v));
  let large=select(u,v,abs(u)<abs(v));
  return signed16(((4095-abs(small))*small+(1+abs(small))*large)>>12u);
}

@compute @workgroup_size(16,8)
fn motion_chroma(@builtin(global_invocation_id) id:vec3u){
  let q=native_position(id);
  if(!in_motion_band(q)){return;}
  let k=array<i32,4>(1,3,3,1);
  var original=vec4i(0);
  var filtered=vec4i(0);
  var green=0u;
  for(var j=0;j<4;j++){
    for(var i=0;i<4;i++){
      let at=q+vec2i(i-2,j-1);
      let ph=u32((at.y&1)*2+(at.x&1));
      let idx=motion_index(at);
      let v=i32(buf_a[idx].x);
      let w=k[j]*k[i];
      original[ph]+=v*w;
      filtered[ph]+=i32(buf_bs[idx+1u].x)*w;
      if(ph==1u||ph==2u){green+=u32(v*select(w,41, (i==1||i==2)&&(j==1||j==2)));}
    }
  }
  let offset=vec4i(table[320],table[321],table[321],table[322])>>vec4u(2u);
  let cap=vec4i(16383+offset.x,table[333],table[333],16383+offset.w);
  original=clamp(original>>vec4u(4u),offset,cap)-offset;
  filtered=clamp(filtered>>vec4u(4u),offset,cap)-offset;
  let red=reference_chroma(original,filtered,0u,table[304]);
  let blue=reference_chroma(original,filtered,3u,table[305]);
  buf_bs[motion_index(q)]=vec4f(vec4i(red,blue,green_centre(q),i32((green*682u)>>16u)));
}

fn motion_guide(q:vec2i)->vec4i {return vec4i(buf_bs[motion_index(q)]);}

fn coloured_base(luma:i32,chroma:vec2i)->vec3f {
  let ratios=vec2i(table[304],table[305]);
  let ob=vec2i(table[320],table[322])>>vec2u(2u);
  let colour=chroma+ob;
  let values=clamp(((luma-(table[321]>>2u))*ratios>>vec2u(8u))+((colour<<vec2u(16u))>>vec2u(16u)),vec2i(0),vec2i(table[333]));
  return vec3f(vec3i(values.x,luma,values.y));
}

@compute @workgroup_size(16,8)
fn motion_bases(@builtin(global_invocation_id) id:vec3u){
  let q=native_position(id);
  if(!in_motion_band(q)){return;}
  let centre=motion_guide(q);
  let ex=vec2i(1,0);
  let ey=vec2i(0,1);
  let top=motion_guide(q-ey);
  let right=motion_guide(q+ex);
  let green=(4*centre.z+top.z+right.z+motion_guide(q-ex).z+motion_guide(q+ey).z+4)>>3u;
  let chroma=(centre.xy+top.xy+right.xy+motion_guide(q+ex-ey).xy)>>vec2u(2u);
  let i=motion_index(q)+1u;
  buf_a[i]=vec4f(coloured_base(green,chroma),0.);
  buf_bs[i]=vec4f(coloured_base(centre.w,centre.xy),0.);
}

fn sharp_reference(centre:i32,h:i32,v:i32,lap:i32,phase_b:bool,green:bool)->i32 {
  if(!phase_b){
    let j=select(297u,274u,green);
    let d=signed16(((lap+8)>>4u)*table[j]>>7u);
    let tail=sign(d)*max(abs(d)-table[j+1u],0);
    return clamp(centre+clamp(tail,table[j+2u],table[j+3u]),0,table[333]);
  }
  let j=select(289u,265u,green);
  let a=clamp(h,-16383,16383);
  let b=clamp(v,-16383,16383);
  var s=signed16((select(b,a,abs(a)>abs(b))*table[j+6u])>>7u);
  s=sign(s)*max(abs(s)-table[j+7u],0);
  for(var n=0u;n<4u;n+=2u){
    let low=table[j+n];
    let high=table[j+n+1u];
    s=clamp(s,low+(clamp(s-low,-32768,32767)>>1u),high+(clamp(s-high,-32768,32767)>>1u));
  }
  return clamp(centre+clamp(s,table[j+4u],table[j+5u]),0,table[333]);
}

@compute @workgroup_size(16,8)
fn motion_finish(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}
  let size=vec2i(vec2u(p.w,p.h));
  let site=canonical_xy(vec2i(id.xy)+vec2i(0,i32(p.first)),2*size);
  if(((site.x^site.y)&1)==0){return;}
  let xy=site/2;
  if(any(xy<vec2i(3))||any(xy>=size-2)){return;}
  let phase_b=(site.y&1)!=0;
  let q=clamp(xy,select(vec2i(9,9),vec2i(9,8),phase_b),size-select(vec2i(10,10),vec2i(9,10),phase_b));
  var h=vec3i(0);
  var v=vec3i(0);
  var lap=vec3i(0);
  var centre=vec3i(0);
  for(var j=-1;j<=1;j++){
    for(var k=-1;k<=1;k++){
      let i=motion_index(q+vec2i(k,j))+1u;
      let code=vec3i(select(buf_a[i].xyz,buf_bs[i].xyz,phase_b));
      if(j==0&&k==0){centre=code;}
      let z=min(code,vec3i(16383));
      h+=z*select(1,2,j==0)*select(-1,2,k==0);
      v+=z*select(1,2,k==0)*select(-1,2,j==0);
      lap+=z*select(select(-1,-2,j==0||k==0),12,j==0&&k==0);
    }
  }
  let index=id.y*2u*p.w+id.x;
  for(var c=0u;c<3u;c++){
    let value=sharp_reference(centre[c],h[c],v[c],lap[c],phase_b,c==1u);
    buf_cent_rg[index][c]=f32(value-table[320u+c])/bitcast<f32>(table[329u+c]);
  }
}

fn plane_idx(q:vec2i, phase:vec2i, step:i32)->u32 {
  let upper=vec2i(i32(2u*p.w)-step,i32(p.rows)-step)+phase;
  let pos=clamp(q,phase,upper);
  return u32(pos.y)*2u*p.w+u32(pos.x);
}
fn spatial_sample(src:u32,center:vec2i,offset:vec2i,c:u32,step:i32)->f32 {
  let ph=center&vec2i(step-1);
  let index=plane_idx(center+step*offset,ph,step);
  if(src==1u){return buf_a[index][c];}
  if(src==2u){return clamp(buf_a[index][c],0.,select(16383.,32767.,c==1u));}
  if(src==3u){return clamp(buf_b[index][c],0.,select(16383.,32767.,c==1u));}
  return clamp(floor(buf_a[index].y),0.,32767.);
}

fn kernels(src:u32,q:vec2i,c:u32,step:i32)->vec3f{
  let v=spatial_sample(src,q,vec2i(0),c,step);
  let lr=spatial_sample(src,q,vec2i(-1,0),c,step)+spatial_sample(src,q,vec2i(1,0),c,step);
  let ud=spatial_sample(src,q,vec2i(0,-1),c,step)+spatial_sample(src,q,vec2i(0,1),c,step);
  let corners=spatial_sample(src,q,vec2i(-1,-1),c,step)+spatial_sample(src,q,vec2i(1,-1),c,step)+spatial_sample(src,q,vec2i(-1,1),c,step)+spatial_sample(src,q,vec2i(1,1),c,step);
  return vec3f(4.*v+2.*(lr+ud)+corners,8.*v-lr-ud-corners,12.*v-2.*(lr+ud)-corners);
}
fn phase_codes(q:vec2i,ph:vec2i,scale:vec3f,black:vec3i)->vec3i {
  let pixel=buf_b[plane_idx(q,ph,2)].xyz;
  let words=vec3i(clamp(floor((pixel*scale+vec3f(black))*.25+.5),vec3f(0.),vec3f(65535.)));
  return (words<<vec3u(2))&vec3i(65535);
}
fn quad_peak(r:i32,gt:i32,gb:i32,b:i32,black:vec3i,gain:vec3i)->i32{
  let signal=vec3i(r,max(gt,gb),b)-black;
  let scaled=(((signal<<vec3u(16u))>>vec3u(16u))*gain)>>vec3u(8u);
  return max(scaled.x,max(scaled.y,scaled.z));
}
fn recovered(sample:i32,peak:i32,c:u32)->i32{
  if(sample<=table[332]){return sample;}
  return clamp(((peak*table[326u+c])>>11u)+table[320u+c],table[332],table[333]);
}
@compute @workgroup_size(16,8)
fn pass_phase_input(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}
  let i=id.y*2u*p.w+id.x;
  let q=vec2i(id.xy);
  let ph=q&vec2i(1);
  let black=vec3i(table[320],table[321],table[322]);
  let scale=bitcast<vec3f>(vec3i(table[329],table[330],table[331]));
  let cur=phase_codes(q,ph,scale,black);
  var value=vec3i(cur.x,2*cur.y,cur.z);
  if(any(cur>vec3i(table[332]))){
    let gain=vec3i(table[323],table[324],table[325]);
    let red=p.cfa_info&3u;
    let dx=vec2i(select(2,-2,(red&1u)!=0u),0);
    let dy=vec2i(0,select(2,-2,(red&2u)!=0u));
    let east=phase_codes(q+dx,ph,scale,black);
    let west=phase_codes(q-dx,ph,scale,black);
    let north=phase_codes(q-dy,ph,scale,black);
    let south=phase_codes(q+dy,ph,scale,black);
    if(cur.x>table[332]){
      let se=phase_codes(q+dx+dy,ph,scale,black);
      value.x=recovered(cur.x,quad_peak(cur.x,east.y,south.y,se.z,black,gain),0u);
    }
    if(cur.y>table[332]){
      let sw=phase_codes(q-dx+dy,ph,scale,black);
      let ne=phase_codes(q+dx-dy,ph,scale,black);
      value.y=recovered(cur.y,quad_peak(west.x,cur.y,sw.y,south.z,black,gain),1u)
             +recovered(cur.y,quad_peak(north.x,ne.y,cur.y,east.z,black,gain),1u);
    }
    if(cur.z>table[332]){
      let nw=phase_codes(q-dx-dy,ph,scale,black);
      value.z=recovered(cur.z,quad_peak(nw.x,north.y,west.y,cur.z,black,gain),2u);
    }
  }
  buf_a[i]=vec4f(vec3f(value),buf_b[i].w);
}
@compute @workgroup_size(16,8)
fn pass4b_prelpf(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}let i=id.y*2u*p.w+id.x;
  var v=vec3f(0.);
  for(var c=0u;c<3u;c++){v[c]=floor((kernels(1u,vec2i(id.xy),c,2).x+8.)/16.);}
  buf_bs[i]=vec4f(v,0.);
}
@compute @workgroup_size(16,8)
fn pass4c_hpf1(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}let i=id.y*2u*p.w+id.x;var v=vec3f(0.);
  for(var c=0u;c<3u;c++){let k=select(256u,280u,c==1u);
    let lap=floor((kernels(2u,vec2i(id.xy),c,2).y+8.)/16.);
    let ceiling=select(48000.,96000.,c==1u);
    v[c]=clamp(buf_bs[i][c]+phase_core(lap,k+1u),0.,ceiling);}
  buf_b[i]=vec4f(v,buf_a[i].w);
}
@compute @workgroup_size(16,8)
fn pass_stage6_mix(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}let i=id.y*2u*p.w+id.x;var v=vec3f(0.);
  for(var c=0u;c<3u;c++){let k=select(256u,280u,c==1u);
    let lap=floor((kernels(3u,vec2i(id.xy),c,2).z+8.)/16.);
    let filtered=i32(buf_b[i][c]+phase_core(lap,k+5u));
    let weight=select(256,i32(floor(buf_b[i].w*256.+.5)),p.flags!=0u);
    let raw_motion=buf_cent_rg[i][c]*bitcast<f32>(table[329u+c])+f32(table[320u+c]);
    let moving=i32(floor(raw_motion+.5))*select(1,2,c==1u);
    v[c]=f32(clamp((filtered*weight+moving*(256-weight))>>8u,0,select(48000,96000,c==1u)));}
  buf_a[i]=vec4f(v,1.);
}
@compute @workgroup_size(16,8)
fn pass_green_detail(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}let i=id.y*2u*p.w+id.x;
  let lap=floor((kernels(4u,vec2i(id.xy),1u,2).z+1.)*.5);
  buf_bs[i].x=core_4b000(lap,table[336],12u,table[337],-table[338],table[338]);
}
fn phase_at(q:vec2i)->u32{return plane_idx(q,q&vec2i(1),2);}
@compute @workgroup_size(16,8)
fn pass_green_phase(@builtin(global_invocation_id) id:vec3u){
  if(id.x>=2u*p.w||id.y>=p.rows){return;}let i=id.y*2u*p.w+id.x;let q=vec2i(id.xy);
  var cross=0.;
  for(var y=-1;y<=1;y+=2){for(var x=-1;x<=1;x+=2){cross+=floor(buf_a[phase_at(q+vec2i(x,y))].y);}}
  cross=floor((cross+4.)*.125);
  let own=floor((floor(buf_a[i].y)+1.)*.5);
  let high=floor((own+cross+buf_bs[i].x+1.)*.5);
  let red_row=((p.cfa_info>>1u)&1u)==((id.y+p.first)&1u);
  let carry=u32(select(cross,own,red_row))&3u;
  buf_b[i].y=clamp(high,1.,16383.)+.25*f32(carry);
  buf_b[i].z=high;
}
fn rb_phase_sample(q:vec2i,c:u32)->f32{
  return floor(buf_a[phase_at(q)][c]);
}
fn rb_phase_direction(q:vec2i,axis:vec2i,c:u32)->f32{
  let index=phase_at(q);
  let center=vec2i(i32(index%(2u*p.w)),i32(index/(2u*p.w)));
  return 2.*clamp(rb_phase_sample(center,c),0.,16383.)
          -clamp(rb_phase_sample(center-2*axis,c),0.,16383.)
          -clamp(rb_phase_sample(center+2*axis,c),0.,16383.);
}

fn native_phase_index(cell:vec2i,phase:vec2i,flip:vec2<bool>)->u32{
  let size=vec2i(i32(p.w),i32(p.h));
  let xy=2*clamp(cell,vec2i(0),size-1)+phase;
  return phase_at(select(xy,2*size-1-xy,flip)-vec2i(0,i32(p.first)));
}
fn rb_carry(xy:vec2i,c:u32)->f32{
  let size=vec2i(i32(p.w),i32(p.h));
  let red=p.cfa_info&3u;
  let flip=vec2<bool>((red&1u)!=0u,(red&2u)!=0u);
  let cell=select(xy/2,size-1-xy/2,flip);
  let block=vec2i(108,72);
  let inset=vec2i(table[334]);
  let start=select(vec2i(0),inset,(cell>=inset)&(cell<size-inset));
  let origin=start+(cell-start)/block*block;
  let pos=cell-origin+1;
  let halfword=2*(pos.y*110+pos.x);
  let mapped=vec2i(halfword%110,halfword/110);
  let extent=min(size-start-origin,block)+2;
  let a=vec2i(1,0);
  let b=vec2i(0,1);
  var bits=0i;
  if(any(mapped>=extent)){
    bits=i32(buf_b[native_phase_index(cell,b,flip)].z);
  }else{
    let src=origin+mapped-1;
    if(any(mapped==vec2i(0))||any(mapped==extent-1)){
      bits=i32(clamp(floor(buf_a[native_phase_index(src,b,flip)][c]),0.,16383.));
    }else{
      let delta=select(vec2i(-1,0),vec2i(0,1),c==2u);
      let v=i32(floor(buf_a[native_phase_index(src,a,flip)][c]));
      let u=i32(floor(buf_a[native_phase_index(src+delta,a,flip)][c]));
      bits=(v+u+2)>>2u;
    }
  }
  return f32(bits&3)*.25;
}
@compute @workgroup_size(16,8)
fn pass5_finish(@builtin(global_invocation_id) id:vec3u){
  let W2=2u*p.w;
  if(id.x>=W2||id.y>=p.count){return;}
  let X=id.x;
  let Y=id.y+p.start;
  let sy=i32(Y-p.first);
  let sx=i32(X);
  let idx0=u32(sy)*W2+X;

  let ph_idx=((Y&1u)*2u)+(X&1u);
  let r_idx=p.cfa_info&3u;
  let b_idx=(p.cfa_info>>2u)&3u;
  var c=1u;
  if(ph_idx==r_idx){c=0u;}
  else if(ph_idx==b_idx){c=2u;}

  let q=vec2i(sx,sy);
  let span_c=p.span_g;
  var base_dn=buf_b[idx0].y;
  if(c!=1u){
    let dx=vec2i(1,0);let dy=vec2i(0,1);
    let hf=rb_phase_direction(q-dy,dx,c)+rb_phase_direction(q+dy,dx,c)
          +rb_phase_direction(q-dx,dy,c)+rb_phase_direction(q+dx,dy,c);
    let h=floor((rb_phase_sample(q-dy,c)+rb_phase_sample(q+dy,c)+2.)*.25);
    let v=floor((rb_phase_sample(q-dx,c)+rb_phase_sample(q+dx,c)+2.)*.25);
    let high=clamp(h+v+core_4b000(hf,table[308],12u,table[309],-table[310],table[310]),1.,16383.);
    base_dn=high+rb_carry(vec2i(i32(X),i32(Y)),c);
  }
  let work=clamp((base_dn-f32(table[320u+c]))/bitcast<f32>(table[329u+c]),0.,span_c);
  let val_14b=work*p.output_gain[ph_idx]+p.black[ph_idx];
  let fl=floor(val_14b);
  let half=val_14b-fl;
  let even=select(fl,fl+1.0,half>0.5||(half==0.5&&(i32(fl)&1)==1));

  let ok_bits=u32(buf_cent_ba[idx0].w+0.5);
  let is_hole=(ok_bits&(1u<<c))==0u;
  result[id.y*W2+X]=u32(clamp(even,0.0,65535.0))|select(0u,65536u,is_hole);
}
