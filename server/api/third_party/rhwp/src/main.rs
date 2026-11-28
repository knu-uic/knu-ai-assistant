//! Original HWP/HWPX -> ordered source blocks. No document export/conversion.
use rhwp::model::{control::Control, image::Picture, paragraph::Paragraph, shape::ShapeObject};
use serde_json::{json, Value};
use std::{env, fs, io::{self, BufWriter, Write}, path::Path};

const REVISION: &str = "03351190ec35436e58cbfee0aa9278a8fdc04a59";
mod legacy_chart;

fn legacy_chart_marker(bytes: &[u8]) -> bool {
    // Identify a Vt chart independently of the upstream numeric layout guard.
    // Recognition does not mean that the source values can be decoded safely.
    [b"VtChart\0".as_slice(),b"VtDataGrid\0".as_slice()].iter()
        .all(|marker|bytes.windows(marker.len()).any(|part|part == *marker))
}

fn binary_references(entries: &[rhwp::model::bin_data::BinData], storage_id: u16) -> Vec<usize> {
    use rhwp::model::bin_data::BinDataType;
    entries.iter().enumerate().filter_map(|(index, entry)| {
        (!matches!(entry.data_type, BinDataType::Link) && entry.storage_id == storage_id)
            .then_some(index + 1)
    }).collect()
}

fn clean(chars: &[char]) -> String {
    chars.iter().copied().filter(|c| (*c >= ' ' || matches!(c, '\n' | '\t')) && *c != '\u{fffc}').collect()
}

fn located(mut node: Value, loc: &Value) -> Value {
    node["source"] = loc.clone();
    node
}

fn child_location(loc: &Value, component: Value) -> Value {
    let mut next = loc.clone();
    next["path"].as_array_mut().unwrap().push(component);
    next
}

fn picture(pic: &Picture, loc: &Value) -> Value {
    located(json!({"type":"image_reference", "binaryId":pic.image_attr.bin_data_id,
        "crop":{"left":pic.crop.left,"top":pic.crop.top,"right":pic.crop.right,"bottom":pic.crop.bottom},
        "href":pic.href}), loc)
}

fn shape(s: &ShapeObject, loc: &Value) -> Vec<Value> {
    let mut nodes = Vec::new();
    match s {
        ShapeObject::Picture(p) => {
            nodes.push(picture(p, loc));
            if let Some(cap) = &p.caption {
                nodes.extend(paragraphs(&cap.paragraphs, &child_location(loc,json!({"kind":"caption"}))));
            }
        }
        ShapeObject::Group(g) => {
            for (index, item) in g.children.iter().enumerate() {
                nodes.extend(shape(item, &child_location(loc,json!({"kind":"group","index":index}))));
            }
            if let Some(cap) = &g.caption {
                nodes.extend(paragraphs(&cap.paragraphs, &child_location(loc,json!({"kind":"caption"}))));
            }
        }
        ShapeObject::Chart(c) => {
            nodes.push(located(json!({"type":"chart","chartType":format!("{:?}",c.chart_type),
                "title":c.title,"legend":c.legend.as_ref().map(|l|json!({"position":format!("{:?}",l.position),"visible":l.visible})),
                "metadataStatus":"partial",
                "xAxis":c.x_axis.as_ref().map(|a|json!({"label":a.label,"labels":a.labels})),
                "yAxis":c.y_axis.as_ref().map(|a|json!({"label":a.label,"labels":a.labels})),
                "series":c.series.iter().map(|s|json!({"name":s.name,"values":s.values,"categories":s.categories})).collect::<Vec<_>>(),
                "rawDataBytes":c.raw_chart_data.len(),"dataStatus":if c.series.is_empty(){"unavailable"}else{"parsed"}}),loc));
            if let Some(cap) = &c.caption {
                nodes.extend(paragraphs(&cap.paragraphs,&child_location(loc,json!({"kind":"caption"}))));
            }
        }
        ShapeObject::Ole(o) => {
            nodes.push(located(json!({"type":"embedded_object","binaryId":o.bin_data_id}),loc));
            if let Some(cap) = &o.caption {
                nodes.extend(paragraphs(&cap.paragraphs,&child_location(loc,json!({"kind":"caption"}))));
            }
        }
        _ => {}
    }
    if let Some(drawing) = s.drawing() {
        if let Some(text) = &drawing.text_box {
            nodes.extend(paragraphs(&text.paragraphs, &child_location(loc,json!({"kind":"text_box"}))));
        }
        if let Some(cap) = &drawing.caption {
            nodes.extend(paragraphs(&cap.paragraphs, &child_location(loc,json!({"kind":"caption"}))));
        }
    }
    nodes
}

fn control(ctrl: &Control, loc: &Value) -> Vec<Value> {
    let mut out = Vec::new();
    match ctrl {
        Control::Table(table) => {
            let cells: Vec<Value> = table.cells.iter().enumerate().map(|(index, cell)| {
                let cell_loc = child_location(loc,json!({"kind":"cell","index":index,"row":cell.row,"column":cell.col}));
                json!({"row":cell.row,"column":cell.col,"rowSpan":cell.row_span,"columnSpan":cell.col_span,
                    "borderFillId":cell.border_fill_id,"source":cell_loc,
                    "blocks":paragraphs(&cell.paragraphs,&cell_loc)})
            }).collect();
            out.push(located(json!({"type":"table","rows":table.row_count,"columns":table.col_count,"cells":cells}),loc));
            if let Some(cap) = &table.caption {
                out.extend(paragraphs(&cap.paragraphs,&child_location(loc,json!({"kind":"caption"}))));
            }
        }
        Control::Picture(pic) => {
            out.push(picture(pic,loc));
            if let Some(cap) = &pic.caption {
                out.extend(paragraphs(&cap.paragraphs,&child_location(loc,json!({"kind":"caption"}))));
            }
        }
        Control::Shape(s) => out.extend(shape(s,loc)),
        Control::Equation(eq) => out.push(located(json!({"type":"equation","text":eq.script,"script":eq.script}),loc)),
        Control::Footnote(note) => out.extend(paragraphs(&note.paragraphs,&child_location(loc,json!({"kind":"footnote"})))),
        Control::Endnote(note) => out.extend(paragraphs(&note.paragraphs,&child_location(loc,json!({"kind":"endnote"})))),
        Control::Header(header) => out.extend(paragraphs(&header.paragraphs,&child_location(loc,json!({"kind":"header"})))),
        Control::Footer(footer) => out.extend(paragraphs(&footer.paragraphs,&child_location(loc,json!({"kind":"footer"})))),
        Control::HiddenComment(comment) => out.extend(paragraphs(&comment.paragraphs,&child_location(loc,json!({"kind":"hidden_comment"})))),
        Control::Hyperlink(link) => {
            // Display text is already in PARA_TEXT; keep the target separately.
            out.push(located(json!({"type":"link","url":link.url}),loc));
        }
        Control::Unknown(_) => out.push(located(json!({"type":"unsupported_control"}),loc)),
        _ => {} // Formatting/field controls do not replace original PARA_TEXT.
    }
    out
}

fn paragraph(p: &Paragraph, loc: &Value) -> Vec<Value> {
    let chars: Vec<char> = p.text.chars().collect();
    let positions = p.control_text_positions();
    let mut events: Vec<(usize,usize)> = positions.iter().enumerate().map(|(i,pos)| ((*pos).min(chars.len()),i)).collect();
    events.sort_by_key(|(pos,index)| (*pos,*index));
    let mut out = Vec::new();
    let mut cursor = 0;
    let emit = |out: &mut Vec<Value>, start: usize, end: usize| {
        let text = clean(&chars[start..end]);
        if !text.is_empty() {
            let mut source = loc.clone();
            source["char_range"] = json!([start,end]);
            out.push(located(json!({"type":"paragraph","text":text}), &source));
        }
    };
    for (pos,index) in events {
        emit(&mut out,cursor,pos);
        let mut source = child_location(loc,json!({"kind":"control","index":index}));
        source["char_range"] = json!([pos,pos]);
        source["placement_basis"] = json!(if p.char_offsets.is_empty() {"parser_fallback"} else {"parser_offset"});
        out.extend(control(&p.controls[index],&source));
        cursor = pos;
    }
    emit(&mut out,cursor,chars.len());
    out
}

fn paragraphs(ps: &[Paragraph], loc: &Value) -> Vec<Value> {
    ps.iter().enumerate().flat_map(|(index,p)| paragraph(p,&child_location(loc,json!({"kind":"paragraph","index":index})))).collect()
}

// Cell fills are image placements too. Preserve their native reference and
// cell anchor, rather than relying on picture controls alone.
fn cell_backgrounds(block: &mut Value, fills: &[rhwp::model::style::BorderFill]) {
    if let Some(cells) = block["cells"].as_array_mut() {
        for cell in cells {
            let id = cell["borderFillId"].as_u64().unwrap_or(0) as usize;
            let image = id.checked_sub(1).and_then(|i| fills.get(i))
                .and_then(|fill| fill.fill.image.as_ref());
            let background = image.map(|image| located(json!({
                "type":"image_reference", "binaryId":image.bin_data_id,
                "placement":"cell_background", "borderFillId":id,
                "fillMode":image.fill_mode, "brightness":image.brightness,
                "contrast":image.contrast, "effect":image.effect,
            }), &child_location(&cell["source"], json!({"kind":"cell_background"}))));
            if let Some(blocks) = cell["blocks"].as_array_mut() {
                for child in blocks.iter_mut() { cell_backgrounds(child, fills); }
                if let Some(background) = background { blocks.insert(0, background); }
            }
        }
    }
}

fn extract(path: &Path, destination: &Path, paginate: bool) -> Result<(), Box<dyn std::error::Error>> {
    let bytes = fs::read(path)?;
    let document = rhwp::parse_document(&bytes)?;
    fs::create_dir_all(destination.join("binaries"))?;
    let mut binaries = Vec::new();
    for binary in &document.bin_data_content {
        // Extension is untrusted input. Native outputs only fixed generated paths.
        let ext: String = binary.extension.chars().filter(|c| c.is_ascii_alphanumeric()).take(12).collect();
        let filename = format!("BIN{:04X}.{}",binary.id,if ext.is_empty(){"bin"}else{&ext});
        let relative = format!("binaries/{filename}");
        fs::write(destination.join(&relative),&binary.data)?;
        let references = binary_references(&document.doc_info.bin_data_list, binary.id);
        // Picture IDs refer to DocInfo record positions, not BINxxxx storage IDs.
        // External references and reordered storage IDs make those numbers differ.
        let chart = if binary.extension == "ooxml_chart" {
            Some(json!({"sourceFormat":"ooxml","xml":String::from_utf8_lossy(&binary.data)}))
        } else if let Some(container) = rhwp::parser::ole_container::parse_ole_container(&binary.data) {
            if let Some(xml) = container.ooxml_chart {
                Some(json!({"sourceFormat":"ooxml","xml":String::from_utf8_lossy(&xml)}))
            } else {
                container.raw_contents.and_then(|raw| {
                    if let Some(chart) = legacy_chart::parse_grid(&raw) {
                        Some(json!({"sourceFormat":"legacy_ole","data":chart,"dataStatus":"parsed"}))
                    } else if legacy_chart_marker(&raw) {
                        Some(json!({"sourceFormat":"legacy_ole","dataStatus":"unavailable","reviewReason":"legacy_chart_layout_unsupported"}))
                    } else { None }
                })
            }
        } else { None };
        for reference in if references.is_empty() { vec![binary.id as usize] } else { references } {
            binaries.push(json!({"binaryId":reference,"storageId":binary.id,"filename":filename,"path":relative,"chart":chart}));
        }
    }
    // Write one host paragraph at a time, rather than caching full JSON and layout.
    let mut writer = BufWriter::new(fs::File::create(destination.join("structure.json"))?);
    let metadata = json!({"schema_version":1,"engine":"rhwp","core_version":rhwp::version(),
        "revision":REVISION,"binaries":binaries,
        "external_references":document.doc_info.bin_data_list.iter().enumerate().filter_map(|(index, entry)| {
            matches!(entry.data_type, rhwp::model::bin_data::BinDataType::Link)
                .then(|| json!({"binaryId":index+1,"absolute_path":entry.abs_path,"relative_path":entry.rel_path}))
        }).collect::<Vec<_>>(),
        "format_version":format!("{}.{}.{}.{}",document.header.version.major,document.header.version.minor,
            document.header.version.build,document.header.version.revision)});
    let metadata = serde_json::to_string(&metadata)?;
    writer.write_all(metadata[..metadata.len()-1].as_bytes())?;
    writer.write_all(b",\"blocks\":[")?;
    let mut first = true;
    for (si,section) in document.sections.iter().enumerate() {
        for (pi,p) in section.paragraphs.iter().enumerate() {
            for mut block in paragraph(p,&json!({"section_index":si,"paragraph_index":pi,"path":[]})) {
                cell_backgrounds(&mut block, &document.doc_info.border_fills);
                if !first { writer.write_all(b",")?; }
                first = false;
                serde_json::to_writer(&mut writer,&block)?;
            }
        }
    }
    writer.write_all(b"]")?;
    if paginate {
        // Move the already parsed document into layout. Avoid from_bytes(), which
        // clears initial field text and normalizes HWPX. Extracted facts stay raw.
        let mut core = rhwp::DocumentCore::new_empty();
        core.set_document(document);
        write!(&mut writer,",\"page_count\":{},\"page_basis\":\"rhwp_layout\"",core.page_count())?;
        fs::write(destination.join("page-items.txt"),core.dump_page_items(None))?;
    }
    writer.write_all(b"}")?;
    writer.flush()?;
    Ok(())
}

fn main() -> Result<(),Box<dyn std::error::Error>> {
    let args: Vec<String> = env::args().collect();
    if args.get(1).map(String::as_str) == Some("--version") {
        println!("knu-hwp-reader 1 rhwp {} {REVISION}",rhwp::version());
        return Ok(());
    }
    if matches!(args.get(1).map(String::as_str), Some("pages") | Some("page-images")) && args.len() == 5 {
        let start: u32 = args[3].parse()?;
        let end: u32 = args[4].parse()?;
        if start == 0 || end < start || end-start >= 4 { return Err(io::Error::other("page range must contain 1-4 pages").into()); }
        let document = rhwp::parse_document(&fs::read(&args[2])?)?;
        let mut core = rhwp::DocumentCore::new_empty();
        core.set_document(document);
        if end > core.page_count() { return Err(io::Error::other("requested page does not exist").into()); }
        let mut pages = Vec::new();
        for page in start..=end {
            let text = core.extract_page_text_native(page-1).map_err(|e| io::Error::other(format!("{e:?}")))?;
            let mut value=json!({"page":page,"page_basis":"rhwp_layout","text":text});
            if args[1]=="page-images" {
                value["svg"]=json!(core.render_page_svg_native(page-1).map_err(|e|io::Error::other(format!("{e:?}")))?);
            }
            pages.push(value);
        }
        println!("{}",json!({"page_count":core.page_count(),"pages":pages}));
        return Ok(());
    }
    if args.len()!=4 { return Err(io::Error::other("usage: knu-hwp-reader extract|text SOURCE OUTPUT_DIR").into()); }
    match args[1].as_str() {
        "extract" => extract(Path::new(&args[2]),Path::new(&args[3]),true),
        "text" => extract(Path::new(&args[2]),Path::new(&args[3]),false),
        _ => Err(io::Error::other("unknown operation").into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rhwp::model::{shape::GroupShape, table::{Table,Cell}};
    fn loc() -> Value { json!({"section_index":0,"paragraph_index":0,"path":[]}) }

    #[test]
    fn picture_reference_is_not_storage_id_and_external_entries_keep_their_slot() {
        use rhwp::model::bin_data::{BinData, BinDataType};
        let entries = vec![BinData {data_type:BinDataType::Embedding,storage_id:12,..Default::default()},
                           BinData::default(),
                           BinData {data_type:BinDataType::Embedding,storage_id:13,..Default::default()}];
        assert_eq!(binary_references(&entries,12),vec![1]);
        assert_eq!(binary_references(&entries,13),vec![3]);
        assert!(binary_references(&entries,0).is_empty());
    }

    #[test]
    fn controls_keep_text_before_and_after_and_surrogates() {
        let p = Paragraph {text:"앞😀뒤".into(),char_offsets:vec![0,1,11],
            controls:vec![Control::Picture(Box::new(Picture::default()))],..Default::default()};
        let nodes = paragraph(&p,&loc());
        assert_eq!(nodes[0]["text"],"앞😀");
        assert_eq!(nodes[1]["type"],"image_reference");
        assert_eq!(nodes[2]["text"],"뒤");
        assert_eq!(nodes[2]["source"]["char_range"],json!([2,3]));
    }

    #[test]
    fn nested_tables_and_group_pictures_keep_their_host() {
        let group = ShapeObject::Group(GroupShape {children:vec![ShapeObject::Picture(Box::new(Picture::default()))],..Default::default()});
        let p = Paragraph {controls:vec![Control::Shape(Box::new(group))],..Default::default()};
        let t = Table {row_count:1,col_count:1,cells:vec![Cell {row_span:1,col_span:1,paragraphs:vec![p],..Default::default()}],..Default::default()};
        let result = control(&Control::Table(Box::new(t)),&loc());
        let image = &result[0]["cells"][0]["blocks"][0];
        assert_eq!(image["type"],"image_reference");
        assert_eq!(image["source"]["path"][0]["kind"],"cell");
        assert_eq!(image["source"]["path"][3]["kind"],"group");
    }

    #[test]
    fn cell_background_reference_keeps_native_id_and_cell_location() {
        use rhwp::model::style::{BorderFill, Fill, ImageFill};
        let t = Table {row_count:1,col_count:1,cells:vec![Cell {
            border_fill_id:2,row_span:1,col_span:1,
            paragraphs:vec![Paragraph {text:"셀 원문".into(),..Default::default()}],
            ..Default::default()}],..Default::default()};
        let fills = vec![BorderFill::default(),BorderFill {
            fill:Fill {image:Some(ImageFill {bin_data_id:7,..Default::default()}),..Default::default()},
            ..Default::default()}];
        let mut result = control(&Control::Table(Box::new(t)),&loc());
        cell_backgrounds(&mut result[0],&fills);
        let blocks = &result[0]["cells"][0]["blocks"];
        assert_eq!(blocks[0]["binaryId"],7);
        assert_eq!(blocks[0]["placement"],"cell_background");
        assert_eq!(blocks[0]["source"]["path"][0]["kind"],"cell");
        assert_eq!(blocks[0]["source"]["path"][1]["kind"],"cell_background");
        assert_eq!(blocks[1]["text"],"셀 원문");
    }

    #[test]
    fn charts_and_unknown_embedded_objects_keep_their_original_slot() {
        use rhwp::model::shape::{ChartShape,OleShape,ChartType,DataSeries};
        let chart = ShapeObject::Chart(Box::new(ChartShape {
            chart_type:ChartType::Line,title:Some("원본 차트".into()),
            series:vec![DataSeries {name:"인원".into(),values:vec![10.0,20.0],categories:vec!["2023".into(),"2024".into()],..Default::default()}],
            ..Default::default()}));
        let p = Paragraph {text:"앞뒤".into(),char_offsets:vec![0,9],
            controls:vec![Control::Shape(Box::new(chart))],..Default::default()};
        let result=paragraph(&p,&loc());
        assert_eq!(result[0]["text"],"앞");
        assert_eq!(result[1]["type"],"chart");
        assert_eq!(result[1]["series"][0]["values"],json!([10.0,20.0]));
        assert_eq!(result[2]["text"],"뒤");
        let ole=shape(&ShapeObject::Ole(Box::new(OleShape {bin_data_id:9,..Default::default()})),&loc());
        assert_eq!(ole[0]["type"],"embedded_object");
        assert_eq!(ole[0]["binaryId"],9);
    }

    #[test]
    fn legacy_chart_recognition_does_not_claim_values_were_decoded() {
        assert!(legacy_chart_marker(b"different header VtChart\0 VtDataGrid\0"));
        assert!(!legacy_chart_marker(b"other object VtDataGrid\0"));
    }
}
