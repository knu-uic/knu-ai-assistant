

def write_docx_package(archive, xml, image, *, image_name="image.png", relationship_id="rId1"):
    """Minimal valid OPC package, with real Word/DrawingML namespaces."""
    xml = xml.replace("urn:w", "http://schemas.openxmlformats.org/wordprocessingml/2006/main").replace("urn:a", "http://schemas.openxmlformats.org/drawingml/2006/main").replace("urn:r", "http://schemas.openxmlformats.org/officeDocument/2006/relationships")
    archive.writestr("[Content_Types].xml", '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="png" ContentType="image/png"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
    archive.writestr("_rels/.rels", '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="main" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
    archive.writestr("word/document.xml", xml)
    archive.writestr("word/_rels/document.xml.rels", f'<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="{relationship_id}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/{image_name}"/></Relationships>')
    archive.writestr("word/media/"+image_name, image)
