//! Synthetic, isolated Android UI feasibility dashboard; no media playback,
//! network, app storage, credentials or production imports.
#![cfg(target_os = "android")]
use slint::{ModelRc, SharedString, VecModel};
use std::rc::Rc;

slint::slint! {
    import { Button, LineEdit, ScrollView } from "std-widgets.slint";

    export struct RaceRow { number: string, name: string, gap: string }

    export component Dashboard inherits Window {
        title: "GrandVisor A2 UI feasibility";
        background: #0c1424;
        preferred-width: 960px;
        preferred-height: 540px;
        in property <[RaceRow]> rows;
        in-out property <int> feeds: 4;
        in-out property <bool> playing: true;
        in-out property <float> font-scale: 1;
        in-out property <string> query: "";

        VerticalLayout {
            padding: 12px;
            spacing: 8px;
            Text {
                text: "GrandVisor · synthetic UI";
                color: #eeeeee;
                font-size: 20px * root.font-scale;
                font-weight: 700;
            }
            HorizontalLayout {
                spacing: 6px;
                Button { text: "1 feed"; clicked => { root.feeds = 1; } }
                Button { text: "4 feeds"; clicked => { root.feeds = 4; } }
                Button { text: "8 feeds"; clicked => { root.feeds = 8; } }
                Button { text: root.playing ? "Pause" : "Play"; clicked => { root.playing = !root.playing; } }
            }
            HorizontalLayout {
                spacing: 6px;
                LineEdit { text <=> root.query; placeholder-text: "Synthetic driver search"; }
                Button { text: "Text 100%"; clicked => { root.font-scale = 1; } }
                Button { text: "Text 200%"; clicked => { root.font-scale = 2; } }
            }
            HorizontalLayout {
                vertical-stretch: 1;
                spacing: 8px;
                Rectangle {
                    horizontal-stretch: 3;
                    background: #17243a;
                    border-radius: 4px;
                    VerticalLayout {
                        spacing: 4px;
                        for row in (root.feeds == 1 ? 1 : root.feeds == 4 ? 2 : 4): HorizontalLayout {
                            spacing: 4px;
                            for col in (root.feeds == 1 ? 1 : 2): Rectangle {
                                background: #263d5d;
                                border-width: 1px;
                                border-color: #6983a5;
                                Text {
                                    text: "Synthetic " + (row * 2 + col + 1);
                                    color: #f5f7fb;
                                    font-size: 14px * root.font-scale;
                                    horizontal-alignment: center;
                                    vertical-alignment: center;
                                }
                            }
                        }
                    }
                }
                ScrollView {
                    horizontal-stretch: 2;
                    VerticalLayout {
                        spacing: 2px;
                        for row in root.rows: Rectangle {
                            height: 30px * root.font-scale;
                            background: #203047;
                            Text {
                                x: 6px;
                                text: row.number + "  " + row.name + "   " + row.gap;
                                color: #eeeeee;
                                font-size: 12px * root.font-scale;
                                vertical-alignment: center;
                            }
                        }
                    }
                }
            }
            Text {
                text: "Synthetic only · no decoder or video surface";
                color: #a8b6ce;
                font-size: 12px * root.font-scale;
            }
        }
    }
}

#[no_mangle]
pub fn android_main(app: slint::android::AndroidApp) {
    slint::android::init(app).expect("isolated Android platform");
    let dashboard = Dashboard::new().expect("synthetic dashboard");
    let rows: Vec<RaceRow> = (1..=20).map(|n| RaceRow {
        number: SharedString::from(n.to_string()),
        name: SharedString::from(format!("Driver {n:02}")),
        gap: SharedString::from(format!("+{}.{:03}", n/3, (n*73)%1000)),
    }).collect();
    dashboard.set_rows(ModelRc::from(Rc::new(VecModel::from(rows))));
    dashboard.run().expect("isolated dashboard event loop");
}
