"""Retain untouched PPTX foreign OLE payloads across a LibreOffice save.

The observed macOS exporter deduplicates different Excel.Chart.8 objects into
one payload. Preserve original bindings by slide and object order, which the
supported operations do not reorder. This is package fidelity, not extraction.
"""
from pathlib import Path
from posixpath import dirname,join,normpath,relpath
import hashlib
from zipfile import ZipFile,ZIP_DEFLATED
from xml.dom import minidom,Node

P='http://schemas.openxmlformats.org/presentationml/2006/main'
R='http://schemas.openxmlformats.org/officeDocument/2006/relationships'
REL='http://schemas.openxmlformats.org/package/2006/relationships'
CT='http://schemas.openxmlformats.org/package/2006/content-types'
MC='http://schemas.openxmlformats.org/markup-compatibility/2006'


def xml(data):
    if b'<!DOCTYPE' in data.upper():raise ValueError('Office XML must not contain a DTD.')
    return minidom.parseString(data)


def rels_name(part):return join(dirname(part),'_rels',Path(part).name+'.rels')


def resolve(part,target):
    value=normpath(join(dirname(part),target)) if not target.startswith('/') else target.lstrip('/')
    if value.startswith('../') or value=='..':raise ValueError('Invalid Office package relationship.')
    return value


def bindings(archive,part):
    name=rels_name(part)
    if name not in archive.namelist():return None,{}
    doc=xml(archive.read(name))
    return doc,{r.getAttribute('Id'):r for r in doc.getElementsByTagNameNS(REL,'Relationship')}


def slides(archive):
    part='ppt/presentation.xml';_,rels=bindings(archive,part)
    doc=xml(archive.read(part))
    return [resolve(part,rels[s.getAttributeNS(R,'id')].getAttribute('Target')) for s in doc.getElementsByTagNameNS(P,'sldId')]


def ole_nodes(node):
    if node.nodeType!=Node.ELEMENT_NODE:return
    if node.namespaceURI==MC and node.localName=='AlternateContent':
        choices=[c for c in node.childNodes if c.nodeType==Node.ELEMENT_NODE and c.localName in ('Choice','Fallback')]
        if choices:yield from ole_nodes(choices[0])
        return
    if node.namespaceURI==P and node.localName=='oleObj':yield node;return
    for child in node.childNodes:yield from ole_nodes(child)


def preserve_foreign_objects(source,target):
    if Path(source).suffix.lower()!='.pptx':return 0
    with ZipFile(source) as original,ZipFile(target) as saved:
        source_slides=slides(original)
        originals=[(part,list(ole_nodes(xml(original.read(part)).documentElement))) for part in source_slides]
        if not any(objects for _,objects in originals):return 0
        if Path(target).suffix.lower()!='.pptx':raise ValueError('Foreign OLE preservation requires PPTX output.')
        if sum(info.file_size for info in original.infolist())>512*1024**2:raise ValueError('Expanded Office source exceeds 512 MiB.')
        target_slides=slides(saved);patches={};removed=set();count=0
        if len(target_slides)<len(source_slides):raise ValueError('Saved presentation lost slides.')
        source_types=xml(original.read('[Content_Types].xml'))
        defaults={n.getAttribute('Extension'):n.getAttribute('ContentType') for n in source_types.getElementsByTagNameNS(CT,'Default')}
        overrides={n.getAttribute('PartName').lstrip('/'):n.getAttribute('ContentType') for n in source_types.getElementsByTagNameNS(CT,'Override')}
        types=xml(saved.read('[Content_Types].xml'));added=set()
        for index,(source_part,objects) in enumerate(originals):
            if not objects:continue
            target_part=target_slides[index];doc=xml(saved.read(target_part));targets=list(ole_nodes(doc.documentElement))
            if len(objects)!=len(targets):raise ValueError('Saved presentation changed foreign OLE object count.')
            _,source_rels=bindings(original,source_part);rel_doc,target_rels=bindings(saved,target_part)
            for item,destination in zip(objects,targets):
                relationship=source_rels[item.getAttributeNS(R,'id')]
                if relationship.getAttribute('TargetMode')=='External':raise ValueError('Editing externally linked OLE objects is unsupported.')
                source_name=resolve(source_part,relationship.getAttribute('Target'));data=original.read(source_name)
                preserved='ppt/embeddings/preserved-'+hashlib.sha256(data).hexdigest()+Path(source_name).suffix
                patches[preserved]=data;count+=1
                identifier='engineOle'+str(count)
                while identifier in target_rels:identifier+='x'
                old=target_rels.get(destination.getAttributeNS(R,'id'))
                if old is not None:removed.add(resolve(target_part,old.getAttribute('Target')))
                destination.setAttributeNS(R,'r:id',identifier)
                destination.setAttribute('progId',item.getAttribute('progId'))
                rel=rel_doc.createElementNS(REL,'Relationship')
                for key,value in {'Id':identifier,'Type':relationship.getAttribute('Type'),'Target':relpath(preserved,dirname(target_part))}.items():rel.setAttribute(key,value)
                rel_doc.documentElement.appendChild(rel)
                if preserved not in added:
                    override=types.createElementNS(CT,'Override');override.setAttribute('PartName','/'+preserved)
                    override.setAttribute('ContentType',overrides.get(source_name,defaults.get(Path(source_name).suffix[1:],'application/vnd.openxmlformats-officedocument.oleObject')))
                    types.documentElement.appendChild(override);added.add(preserved)
            referenced={a.value for element in doc.getElementsByTagName('*') for a in element.attributes.values() if a.namespaceURI==R}
            for identifier,rel in target_rels.items():
                if rel.getAttribute('Type').endswith('/oleObject') and identifier not in referenced:rel_doc.documentElement.removeChild(rel)
            patches[target_part]=doc.toxml(encoding='UTF-8');patches[rels_name(target_part)]=rel_doc.toxml(encoding='UTF-8')
        # Drop only replaced payloads with no remaining package relationship.
        referenced=set()
        for name in saved.namelist():
            if not name.endswith('.rels'):continue
            part=join(dirname(dirname(name)),Path(name).name[:-5])
            for rel in xml(patches.get(name,saved.read(name))).getElementsByTagNameNS(REL,'Relationship'):
                if rel.getAttribute('TargetMode')!='External':referenced.add(resolve(part,rel.getAttribute('Target')))
        removed-=referenced
        for node in list(types.getElementsByTagNameNS(CT,'Override')):
            if node.getAttribute('PartName').lstrip('/') in removed:types.documentElement.removeChild(node)
        patches['[Content_Types].xml']=types.toxml(encoding='UTF-8')
        temporary=Path(target).with_suffix('.preserved.pptx')
        with ZipFile(temporary,'w',compression=ZIP_DEFLATED) as output:
            for info in saved.infolist():
                if info.filename not in patches and info.filename not in removed:output.writestr(info,saved.read(info.filename))
            for name,data in patches.items():output.writestr(name,data)
    temporary.replace(target)
    return count
