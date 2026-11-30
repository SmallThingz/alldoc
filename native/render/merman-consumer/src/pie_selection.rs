//! Plain stock pies on the reader's white canvas: typed leaf identity, direct final glyphs only.
use super::{CapturedFrame, CapturedPaintReceipt, Document, HashMap, Node, ProjectedCoordinates,
    class_vector_gap, projected_label_root};
use merman_render::model::PieSelectionPaint;

const CSS: [u8; 32] = [0xa9,0x9d,0xe0,0xf0,0x71,0x64,0x64,0x24,0xc4,0x34,0xba,0x78,0x61,0x03,0x45,0x0d,0x70,
    0x77,0x9a,0xe5,0xb9,0x5a,0x68,0xbb,0xa0,0x39,0x56,0x30,0xa3,0x75,0xef,0x42];
fn plain(text: &str) -> bool {
    !text.is_empty() && text.len() <= 1024 && text.trim() == text && !text.chars().any(char::is_control)
}

fn word(s: &str) -> (&str,&str) {
    let end = s.find(char::is_whitespace).unwrap_or(s.len());
    (&s[..end], s[end..].trim_start())
}

// Ownership comes from the canonical model. Only account for declarations that could collapse
// onto the same displayed name; never derive formatted values or individual glyphs from source.
fn source_owners<'a>(source: &str, title: &str, labels: impl Iterator<Item=&'a str>) -> bool {
    if !plain(title) || source.contains("%%{") { return false; }
    let mut lines = source.lines().map(str::trim).filter(|s| !s.is_empty() && !s.starts_with("%%"));
    let Some(header) = lines.next() else { return false };
    let (family,mut title_line) = word(header);
    if !family.eq_ignore_ascii_case("pie") { return false; }
    let (option,rest) = word(title_line);
    if option.eq_ignore_ascii_case("showData") { title_line = rest; }
    if title_line.is_empty() { title_line = lines.next().unwrap_or(""); }
    let (key,value) = word(title_line);
    if !key.eq_ignore_ascii_case("title") || value != title { return false; }
    for name in labels {
        let Some((label,tail)) = lines.next().and_then(|s| s.strip_prefix('"')).and_then(|s| s.split_once('"')) else { return false };
        if !plain(name) || label != name || !tail.trim_start().strip_prefix(':').and_then(|v| v.trim().parse::<f64>().ok())
            .is_some_and(|v| v.is_finite() && v > 0.) { return false; }
    }
    lines.next().is_none()
}

// Copy needs verifiably visible ink. Contrast targeting belongs to the stock painter.
// This CSS hash fixes slice opacity to 0.7 on opaque white. Bound both 8-bit alpha rounding
// directions and one CSSOM channel step so quantization cannot collapse ink and backing.
fn distinguishable_slice(color: &str, ink: [u8;3]) -> bool {
    let Some(rgb) = color.strip_prefix("rgb(").and_then(|v|v.strip_suffix(')')) else { return false };
    let mut channels = rgb.split(',').map(|s| s.trim().parse::<u8>());
    let [Some(Ok(r)),Some(Ok(g)),Some(Ok(b))] = [channels.next(),channels.next(),channels.next()] else { return false };
    channels.next().is_none() && [r,g,b].into_iter().zip(ink).any(|(c,fg)| {
        let min=(179*u32::from(c.saturating_sub(1))+76*255)/255;
        let max=(178*u32::from(c.saturating_add(1))+77*255).div_ceil(255);
        !(min..=max).contains(&u32::from(fg))
    })
}

type Box4 = [f64; 4];
fn inside(outer: Box4, inner: Box4) -> f64 {
    (inner[0]-outer[0]).min(inner[1]-outer[1]).min(outer[2]-inner[2]).min(outer[3]-inner[3])
}

// Coordinates are relative to the circle center. For a major wedge one entire half-plane is
// sufficient; a minor wedge needs both. Rounded path endpoints deviate by <0.001 per axis.
fn sector_gap([left,top,right,bottom]: Box4, start: f64, end: f64, radius: f64) -> Option<f64> {
    let span = end-start;
    if !(span > 0. && span < std::f64::consts::TAU) || start < 0. || end > std::f64::consts::TAU + 1e-10
        || radius != 185. { return None; }
    let mut a = f64::INFINITY; let mut b = f64::INFINITY; let mut far: f64 = 0.;
    for (x,y) in [(left,top),(right,top),(left,bottom),(right,bottom)] {
        a = a.min(start.cos()*x + start.sin()*y);
        b = b.min(-end.cos()*x - end.sin()*y);
        far = far.max(x.hypot(y));
    }
    // Default stroke width 2. Reserve full miter limit (4 half-widths) at all vertices,
    // including the center; straight radial segments need only the half width.
    let near_center = (left.max(-right).max(0.)).hypot(top.max(-bottom).max(0.));
    let radial = if span <= std::f64::consts::PI { a.min(b) } else { a.max(b) };
    let gap = (radial - 1.01).min(radius-far-4.01).min(near_center-4.01);
    (gap.is_finite() && gap > 0.).then_some(gap)
}

fn order(count: usize) -> Vec<usize> {
    std::iter::once(count).chain(0..count).chain(count+1..2*count+1).collect()
}

fn children<'d,'x>(node: Node<'d,'x>) -> Vec<Node<'d,'x>> {
    node.children().filter(Node::is_element).collect()
}

pub(super) fn inventory(source: &str, doc: &Document<'_>, paint: &PieSelectionPaint,
    receipts: &[CapturedPaintReceipt], occurrences: &HashMap<usize,usize>, vb: Box4,
) -> Option<(Vec<usize>, f64, Vec<Box4>, Vec<CapturedFrame>)> {
    let layout = &paint.layout;
    let n = layout.slices.len();
    let count = 2*n+1;
    let title = layout.title.as_deref()?;
    if !(2..=16).contains(&n) || layout.legend_items.len() != n || paint.wedge_paths.len() != n || paint.legend_paint.len() != n
        || receipts.len() != count || occurrences.len() != count
        || !source_owners(source, title, layout.legend_items.iter().map(|e|e.label.as_str())) { return None; }
    let coords = ProjectedCoordinates::new(vb)?;
    let [vx,vy,w,h] = vb;
    let root = projected_label_root(doc, None, 2242, CSS)?;
    if root.attribute("aria-roledescription") != Some("pie") || doc.descendants().filter(Node::is_element)
        .any(|n| n.tag_name().namespace() != Some("http://www.w3.org/2000/svg")) { return None; }
    let top = children(root);
    let [style,empty,chart] = top.as_slice() else { return None };
    if !style.has_tag_name("style") || !empty.has_tag_name("g") || empty.attributes().len()!=0 || empty.first_element_child().is_some()
        || !chart.has_tag_name("g") || chart.attributes().len()!=1 { return None; }
    let center = coords.translation(chart.attribute("transform")?)?;
    if center != [layout.center_x,layout.center_y] || layout.outer_radius != 186. || layout.radius != 185. { return None; }
    let [cx,cy] = center;
    let body = children(*chart);
    if body.len()!=n+2 || !body[0].has_tag_name("g") || body[0].attributes().len()!=0 { return None; }
    let art = children(body[0]);
    if art.len() != 1+2*n { return None; }
    let ring = art[0];
    if !ring.has_tag_name("circle") || ring.attributes().len()!=4 || ring.first_element_child().is_some()
        || ring.attribute("class")!=Some("pieOuterCircle") || ring.attribute("r")!=Some("186")
        || ring.attribute("cx")!=Some("0") || ring.attribute("cy")!=Some("0") { return None; }
    let mut frames = Vec::with_capacity(count);
    let mut ink_rows = Vec::with_capacity(count);
    let mut swatches = Vec::with_capacity(n);
    let mut gap = f64::INFINITY;
    let mut bind = |i: usize, wrapper: Node<'_, '_>, expected: &str, fill: &str, xy: [f64;2]| {
        let transform = wrapper.attribute("transform").unwrap_or("none");
        let style = format!("opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;overflow:visible!important;transform:{transform}!important;transform-origin:0 0!important;fill-opacity:1!important;");
        if !wrapper.has_tag_name("g") || wrapper.attribute("style") != Some(style.as_str()) { return None; }
        let glyphs = wrapper.first_element_child()?;
        // All ancestors and their transforms are enumerated below. The stock sheet and exact
        // wrapper plus the validated isolated glyph group exclude other paint/clip transforms.
        let offset = glyphs.range().start;
        if frames.len() != i || glyphs.next_sibling_element().is_some()
            || glyphs.first_element_child().is_none() || !glyphs.children().filter(Node::is_element).all(|p| p.attribute("fill")==Some(fill)) { return None; }
        let r = receipts.get(*occurrences.get(&offset)?)?;
        if r.paint.logical_text != expected || !coords.contains(r.left,r.baseline)
            || r.paint.glyphs.iter().any(|g| !(1e-7..=16.).contains(&g.scale) || !coords.contains(g.x,g.y))
            || !r.paint.every_positioned_point(|x,y| coords.contains(x,y)) { return None; }
        let (x,y) = (xy[0]+r.left,xy[1]+r.baseline);
        let ink = [x+r.paint.ink_left,y+r.paint.ink_top,x+r.paint.ink_right,y+r.paint.ink_bottom];
        frames.push(CapturedFrame { group_offset: offset, occurrence_offset: offset,
            matrix: [1.,0.,0.,1.,xy[0],xy[1]] });
        ink_rows.push(ink);
        Some(ink)
    };
    for (i,slice) in layout.slices.iter().enumerate() {
        let wedge = art[1+i]; let row = art[1+n+i];
        if !wedge.has_tag_name("path") || wedge.attributes().len()!=3 || wedge.first_element_child().is_some()
            || wedge.attribute("d")!=Some(paint.wedge_paths[i].as_str()) || wedge.attribute("class")!=Some("pieCircle")
            || wedge.attribute("fill")!=Some(slice.fill.as_str())
            || row.attributes().len()!=3 || row.attribute("class")!=Some("slice")
            || coords.translation(row.attribute("transform")?)? != [slice.text_x,slice.text_y] { return None; }
        let expected_ink = if paint.darker_percentages.contains(&i) { "#202020" } else { "#333" };
        let [l,t,r,b] = bind(i,row,&format!("{}%",slice.percent),expected_ink,[cx+slice.text_x,cy+slice.text_y])?;
        gap = gap.min(sector_gap([l-cx,t-cy,r-cx,b-cy],slice.start_angle,slice.end_angle,layout.radius)?);
    }
    let heading = body[1];
    if heading.attributes().len()!=4 || heading.attribute("x")!=Some("0") || heading.attribute("y")!=Some("-200")
        || heading.attribute("class")!=Some("pieTitleText") { return None; }
    let title_ink = bind(n,heading,title,"black",center)?;
    // Right-side, top-down legend only. The title and legend are on the white canvas.
    let outside_paint = (layout.outer_radius+1.).max(layout.radius+4.01);
    gap = gap.min(cy-outside_paint-title_ink[3]);
    for (i,item) in layout.legend_items.iter().enumerate() {
        let legend = body[2+i];
        if !legend.has_tag_name("g") || legend.attributes().len()!=2 || legend.attribute("class")!=Some("legend")
            || coords.translation(legend.attribute("transform")?)? != [layout.legend_x,item.y]
            || i>0 && item.y <= layout.legend_items[i-1].y { return None; }
        let parts = children(legend); let [rect,row] = parts.as_slice() else { return None };
        let (text, source_style) = &paint.legend_paint[i];
        let (color,rest) = source_style.strip_prefix("fill: ")?.split_once("; stroke: ")?;
        let channel = if paint.darker_percentages.contains(&i) { 32 } else { 51 };
        if rest.strip_suffix(';')!=Some(color) || !distinguishable_slice(color,[channel;3]) { return None; }
        let style = format!("fill:{color};stroke:{color}");
        if !rect.has_tag_name("rect") || rect.attributes().len()!=3 || rect.first_element_child().is_some()
            || rect.attribute("width")!=Some("18") || rect.attribute("height")!=Some("18")
            || rect.attribute("style")!=Some(style.as_str()) || row.attributes().len()!=3
            || row.attribute("x")!=Some("22") || row.attribute("y")!=Some("14") { return None; }
        let (x,y) = (cx+layout.legend_x,cy+item.y);
        swatches.push([x-0.5,y-0.5,x+18.5,y+18.5]);
        let ink = bind(n+1+i,*row,text,"black",[x,y])?;
        gap = gap.min(ink[0]-cx-outside_paint);
    }
    for (i,&ink) in ink_rows.iter().enumerate() {
        gap = gap.min(inside([vx,vy,vx+w,vy+h],ink));
        for &other in ink_rows[i+1..].iter().chain(&swatches) { gap=gap.min(class_vector_gap(ink,other)?); }
    }
    // Float fit reserve is in vector units. Android additionally requires >2 device pixels.
    let gap = gap - w.max(h)/16_384.;
    if !gap.is_finite() || gap<=0. { return None; }
    // Some legal face ascenders extend beyond the viewport or into an adjacent legend row.
    // Split between the actual ink bounds, leaving a positive interval between touch regions.
    let mut clips = vec![[0.,0.,1.,1.]; count];
    for i in n+1..count-1 {
        let bottom = ink_rows[i][3];
        let space = ink_rows[i+1][1]-bottom;
        if space <= h/16384. { return None; }
        clips[i][3] = (bottom+space*0.4-vy)/h;
        clips[i+1][1] = (bottom+space*0.6-vy)/h;
    }
    Some((order(n),gap,clips,frames))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn complete_left_chart_then_right_legend() {
        let paint = ["79%","17%","3%","Pets adopted by volunteers","Dogs","Cats","Rats"];
        let rows:Vec<_> = order(3).into_iter().map(|i|paint[i]).collect();
        assert_eq!(rows.join("\n"),"Pets adopted by volunteers\n79%\n17%\n3%\nDogs\nCats\nRats");
        assert_eq!(rows[4..=5], ["Dogs","Cats"]);
        assert_eq!(rows[3..=4], ["3%","Dogs"]);
    }
    #[test]
    fn opposite_painted_half_labels_keep_both_equal_percentages() {
        let p = std::f64::consts::PI;
        assert!(sector_gap([122.,-15.,150.,1.],0.,p,185.).is_some());
        assert!(sector_gap([-150.,-15.,-122.,1.],p,2.*p,185.).is_some());
        let rows = ["50%","50%","T","A","B"];
        assert_eq!(order(2).into_iter().map(|i|rows[i]).collect::<Vec<_>>(),["T","50%","50%","A","B"]);
    }
    #[test]
    fn narrow_sector_rejects_ink_crossing_its_edge() {
        let start = std::f64::consts::TAU*471./486.;
        assert!(sector_gap([-22.45,-150.60,-3.47,-137.92],start,std::f64::consts::TAU,185.).is_some_and(|g| g>2.));
        assert!(sector_gap([-22.45,-150.60,1.,-137.92],start,std::f64::consts::TAU,185.).is_none());
    }
    #[test]
    fn common_headers_labels_and_actual_default_slice_colors() {
        assert!(source_owners("pie showData\ntitle Étude (2024)\n\"R&D – 東京\" : 2\n", "Étude (2024)", ["R&D – 東京"].into_iter()));
        // Old #333 is below the appearance target on the ninth stock red, yet is visibly painted.
        for channel in [32,51] { assert!(distinguishable_slice("rgb(255, 32, 32)",[channel;3])); }
        assert!(!distinguishable_slice("rgb(255, 255, 255)",[255;3]));
        assert!(!distinguishable_slice("rgb(0, 0, 0)",[77;3]));
        assert!(!distinguishable_slice("rgba(255, 32, 32, 0)",[51;3]));
    }
    #[test]
    fn rejects_ambiguous_and_unpainted_declarations() {
        assert!(!source_owners("pie title T\n\"A\" : 2\n\"A\" : 3\n", "T", ["A"].into_iter()));
        assert!(source_owners("pie showData title T\n\"A\" : 2", "T", ["A"].into_iter()));
        assert!(!source_owners("pie title T\n\" A\" : 2", "T", ["A"].into_iter()));
    }
}
