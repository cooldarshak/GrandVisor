//! Isolated host UI-model candidate. Not packaged into the Android app.
#![deny(unsafe_code)]
fn width(available_width: f32, posters: bool, font_scale: f32, portrait: bool) -> f32 {
    let width=if available_width.is_finite()&&available_width>0.0{available_width}else{320.0};
    let scale=if font_scale.is_finite(){font_scale.clamp(1.0,2.0)}else{1.0};
    let available=(width-40.0).max(1.0);
    if portrait&&(1.0..=719.999_f32).contains(&width) {
        if scale>=1.75||width<320.0{return available;}
        let target=if width<500.0{
            available*if posters{0.55}else{0.60}
        }else{
            (if posters{224.0_f32}else{264.0_f32}).min(available*if posters{0.36}else{0.42})
        };
        return (target*(1.0+(scale-1.0)*0.16)).clamp(available.min(154.0),available);
    }
    let preferred=(if posters{150.0}else{250.0})*(1.0+(scale-1.0)*0.35);
    let columns=(((available+12.0)/(preferred+12.0)) as i32).clamp(1,if posters{7}else{5}) as f32;
    let fitted=(available-12.0*(columns-1.0))/columns;
    fitted.clamp(available.min(if posters{120.0}else{185.0}),available.min(360.0))
}
#[allow(unsafe_code)]
#[no_mangle]
pub extern "system" fn Java_app_grandvisor_A2CardProbe_nativeWidth(
    _env:*mut core::ffi::c_void,_class:*mut core::ffi::c_void,
    available:f32,posters:u8,scale:f32,portrait:u8,
)->f32 {width(available,posters!=0,scale,portrait!=0)}
