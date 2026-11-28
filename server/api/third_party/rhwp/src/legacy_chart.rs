//! Bounded reader for the VtChart v6 / VtDataGrid v1 typed matrix layout.
//! Does not scan for plausible numbers, infer series/axis roles, or render a document.
//! Unsupported object versions, value flags and references fail closed.
//! 본 제품은 (주)한글과컴퓨터의 글 문서 파일(.hwp) 공개 문서를 참고하여 개발하였습니다.
//! Spec: https://cdn.hancom.com/link/docs/한글문서파일형식_차트_revision1.2.pdf
//! Base-class matrix serialization was also checked against hwplib basic/차트.hwp.

use encoding_rs::EUC_KR;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
    types: HashMap<u32, String>,
    objects: HashSet<u32>,
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?;
        let part = self.bytes.get(self.pos..end)?;
        self.pos = end;
        Some(part)
    }
    fn u16(&mut self) -> Option<u16> { Some(u16::from_le_bytes(self.take(2)?.try_into().ok()?)) }
    fn u32(&mut self) -> Option<u32> { Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?)) }

    fn type_name(&mut self, version: u16) -> Option<String> {
        let id = self.u32()?;
        if let Some(name) = self.types.get(&id) { return Some(name.clone()); }
        let len = self.u16()? as usize;
        if !(2..=64).contains(&len) || self.types.len() >= 32 { return None; }
        let name = self.take(len)?;
        if name.last() != Some(&0) { return None; }
        let name = std::str::from_utf8(&name[..len-1]).ok()?.to_owned();
        if self.u16()? != version || self.types.values().any(|other| *other == name) { return None; }
        self.types.insert(id, name.clone());
        Some(name)
    }
    fn expect_type(&mut self, name: &str, version: u16) -> Option<()> {
        (self.type_name(version)? == name).then_some(())
    }
    fn object_id(&mut self) -> Option<bool> {
        let id = self.u32()?;
        if id == u32::MAX { return Some(false); }
        // Repeated object IDs may be reference-only; that layout is not supported.
        self.objects.insert(id).then_some(true)
    }
    fn text(&mut self) -> Option<String> {
        let len = self.u16()? as usize;
        if len > 16_384 { return None; }
        let bytes = self.take(len)?;
        // The stored payload length excludes the final byte terminator.
        if self.take(1)? != [0] { return None; }
        let ansi_end = bytes.iter().position(|b| *b == 0)?;
        // v1 stores ANSI + NUL + NUL + the equivalent UTF-16LE + terminator.
        if bytes.get(ansi_end + 1) != Some(&0) { return None; }
        let wide = bytes.get(ansi_end + 2..)?;
        if wide.len() < 2 || wide.len() % 2 != 0 || !wide.ends_with(&[0, 0]) { return None; }
        let chars = wide[..wide.len()-2].chunks_exact(2).map(|p| u16::from_le_bytes([p[0], p[1]])).collect::<Vec<_>>();
        let text = String::from_utf16(&chars).ok()?;
        let (ansi, _, errors) = EUC_KR.decode(&bytes[..ansi_end]);
        if errors || ansi != text || text.contains('\0') { return None; }
        Some(text)
    }
    fn cell(&mut self) -> Option<Value> {
        let start = self.pos;
        if !self.object_id()? { return Some(json!({"value":null,"valueType":"empty","byteRange":[start,self.pos]})); }
        let kind = self.type_name(1)?;
        let value_start = self.pos;
        let value = match kind.as_str() {
            "VtString" => self.text()?,
            "VtInteger" => (self.u32()? as i32).to_string(),
            "VtDouble" => {
                let value = f64::from_le_bytes(self.take(8)?.try_into().ok()?);
                if !value.is_finite() { return None; }
                value.to_string()
            }
            _ => return None,
        };
        let value_end = self.pos;
        self.expect_type("VtValue", 1)?;
        if self.u32()? != 4 { return None; }
        Some(json!({"value":value,"valueType":kind,"byteRange":[start,self.pos],"valueByteRange":[value_start,value_end]}))
    }
}

/// Read the data grid, not the visual chart's axis/series arrangement or title.
/// Returns exact cell values and offsets in the original OLE Contents stream.
pub fn parse_grid(bytes: &[u8]) -> Option<Value> {
    if bytes.len() > 64 * 1024 * 1024 || !bytes.starts_with(&0x0001_0000u32.to_le_bytes()) { return None; }
    let marker = b"\x08\0VtChart\0\x06\0";
    let starts = bytes.get(..bytes.len().min(4096))?.windows(marker.len()).enumerate()
        .filter_map(|(i, part)| (part == marker).then_some(i)).collect::<Vec<_>>();
    if starts.len() != 1 { return None; }
    let start = starts[0].checked_sub(8)?;
    let mut r = Reader { bytes, pos:start, types:HashMap::new(), objects:HashSet::new() };
    if !r.object_id()? { return None; }
    r.expect_type("VtChart", 6)?;
    let grid_start = r.pos;
    if !r.object_id()? { return None; }
    r.expect_type("VtDataGrid", 1)?;
    r.expect_type("VtMatrix", 1)?;
    r.expect_type("VtCollection", 1)?;
    if r.u16()? != 0 { return None; }
    r.expect_type("VtObject", 1)?;
    let matrix_rows = r.u16()? as usize;
    let matrix_columns = r.u16()? as usize;
    let cell_count = matrix_rows.checked_mul(matrix_columns)?;
    if matrix_rows < 2 || matrix_columns < 2 || cell_count > 65_536 { return None; }
    let mut cells = Vec::with_capacity(cell_count);
    for _ in 0..cell_count { cells.push(r.cell()?); }
    let column_label_count = r.u16()?;
    let row_label_count = r.u16()?;
    let columns = r.u16()? as usize;
    let rows = r.u16()? as usize;
    // Only one row/column label level is implemented. Never flatten unknown levels.
    if column_label_count != 1 || row_label_count != 1 || columns + 1 != matrix_columns || rows + 1 != matrix_rows
        || !cells[0]["value"].is_null() { return None; }
    let text_cell = |index:usize| -> Option<String> {
        (cells[index]["valueType"] == "VtString").then(|| cells[index]["value"].as_str().map(str::to_owned)).flatten()
    };
    let column_labels = (1..matrix_columns).map(text_cell).collect::<Option<Vec<_>>>()?;
    let row_labels = (1..matrix_rows).map(|row| text_cell(row*matrix_columns)).collect::<Option<Vec<_>>>()?;
    let mut data = Vec::new();
    for row in 1..matrix_rows {
        data.push((1..matrix_columns).map(|col| cells[row*matrix_columns+col].clone()).collect::<Vec<_>>());
    }
    Some(json!({"dataTable":{"rowLabels":row_labels,"columnLabels":column_labels,"cells":data},
        "dataProvenance":{"stream":"Contents","layout":"vtchart6_datagrid1_matrix1",
            "byteRange":[grid_start,r.pos],"rowCount":rows,"columnCount":columns},
        "metadataStatus":"unavailable"}))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn named(out:&mut Vec<u8>, id:u32, name:&str, version:u16) {
        out.extend(id.to_le_bytes()); out.extend(((name.len()+1) as u16).to_le_bytes());
        out.extend(name.as_bytes()); out.push(0); out.extend(version.to_le_bytes());
    }
    fn fixture() -> Vec<u8> {
        let mut b = Vec::from(0x0001_0000u32.to_le_bytes());
        b.extend([0;32]); b.extend(0u32.to_le_bytes()); named(&mut b,0,"VtChart",6);
        b.extend(1u32.to_le_bytes()); named(&mut b,1,"VtDataGrid",1);
        named(&mut b,2,"VtMatrix",1); named(&mut b,3,"VtCollection",1); b.extend(0u16.to_le_bytes());
        named(&mut b,4,"VtObject",1); b.extend(3u16.to_le_bytes()); b.extend(3u16.to_le_bytes());
        b.extend(u32::MAX.to_le_bytes());
        // Row-major table: labels may contain digits. Negative, zero and fractional values are valid.
        let values = [("VtString","열1"),("VtString","열2"),("VtString","행1"),("VtInteger","-5"),
            ("VtInteger","0"),("VtString","행2"),("VtDouble","1.25"),("empty","")];
        let mut declared = HashSet::new();
        for (i,(kind,text)) in values.iter().enumerate() {
            if *kind == "empty" { b.extend(u32::MAX.to_le_bytes()); continue; }
            b.extend(((i+2) as u32).to_le_bytes());
            let ty = match *kind {"VtString"=>5,"VtInteger"=>7,_=>8};
            if declared.insert(ty) { named(&mut b,ty,kind,1); } else { b.extend(ty.to_le_bytes()); }
            match *kind {
                "VtString" => {
                    let (ansi,_,errors) = EUC_KR.encode(text); assert!(!errors);
                    let mut payload = ansi.to_vec(); payload.extend([0,0]);
                    for unit in text.encode_utf16() { payload.extend(unit.to_le_bytes()); } payload.extend([0,0]);
                    b.extend((payload.len() as u16).to_le_bytes()); b.extend(payload); b.push(0);
                }
                "VtInteger" => b.extend(text.parse::<i32>().unwrap().to_le_bytes()),
                _ => b.extend(text.parse::<f64>().unwrap().to_le_bytes()),
            }
            if declared.insert(6) { named(&mut b,6,"VtValue",1); } else { b.extend(6u32.to_le_bytes()); }
            b.extend(4u32.to_le_bytes());
        }
        for n in [1u16,1,2,2] { b.extend(n.to_le_bytes()); } b
    }
    #[test]
    fn typed_values_keep_grid_roles_sign_zero_fraction_and_empty() {
        let grid = parse_grid(&fixture()).unwrap();
        assert_eq!(grid["dataTable"]["columnLabels"],json!(["열1","열2"]));
        assert_eq!(grid["dataTable"]["rowLabels"],json!(["행1","행2"]));
        assert_eq!(grid["dataTable"]["cells"][0][0]["value"],"-5");
        assert_eq!(grid["dataTable"]["cells"][0][1]["value"],"0");
        assert_eq!(grid["dataTable"]["cells"][1][0]["value"],"1.25");
        assert!(grid["dataTable"]["cells"][1][1]["value"].is_null());
        assert!(grid.get("series").is_none());
    }
    #[test]
    fn truncated_unknown_versions_dimensions_and_values_fail_closed() {
        let original = fixture();
        for end in 0..original.len() { assert!(parse_grid(&original[..end]).is_none(),"accepted truncated length {end}"); }
        let mut bytes = original.clone();
        let at = bytes.windows(11).position(|w| w == b"VtDataGrid\0").unwrap()+11;
        bytes[at]=2; assert!(parse_grid(&bytes).is_none());
        let mut bytes = original.clone(); let n = bytes.len(); bytes[n-2]=9; assert!(parse_grid(&bytes).is_none());
        let mut bytes = original.clone();
        let at = bytes.windows(9).position(|w| w == b"VtDouble\0").unwrap()+11;
        bytes[at..at+8].copy_from_slice(&f64::NAN.to_le_bytes()); assert!(parse_grid(&bytes).is_none());
        let mut bytes = original; let n = bytes.len(); bytes[n-12]=3; assert!(parse_grid(&bytes).is_none());
    }
}
