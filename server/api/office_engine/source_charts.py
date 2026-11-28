"""Saved BIFF chart records for metadata that an Office import may normalize."""
import io
import struct
import olefile
from .biff import parse_biff_chart


def records(data,start=0):
    while start+4<=len(data):
        sid,size=struct.unpack_from('<HH',data,start);end=start+4+size
        if end>len(data):raise ValueError('Truncated BIFF chart source.')
        yield start,end,sid,data[start+4:end]
        start=end


def source_charts(data,active_only=True):
    try:
        with olefile.OleFileIO(io.BytesIO(data)) as storage:
            name='Workbook' if storage.exists('Workbook') else 'Book'
            stream=storage.openstream(name).read()
        if len(stream)<8 or struct.unpack_from('<H',stream,4)[0]!=0x600:return []
        bounds=[];active=0
        for start,end,sid,raw in records(stream):
            if sid==0x3d and len(raw)>=12:active=struct.unpack_from('<H',raw,10)[0]
            if sid==0x85 and len(raw)>=8:
                count,wide=raw[6],raw[7]&1
                name=raw[8:8+count*(2 if wide else 1)].decode('utf-16-le' if wide else 'latin1')
                bounds.append((struct.unpack_from('<I',raw)[0],name))
            if sid==0xa:break
        charts=[]
        for index,(start,name) in enumerate(bounds):
            if active_only and index!=active:continue
            depth=0;chart=None
            for start,end,sid,raw in records(stream,start):
                if sid==0x809:
                    depth+=1
                    if len(raw)>=4 and struct.unpack_from('<H',raw,2)[0]==0x20:chart=start
                if sid==0xa:
                    if chart is not None:
                        parsed=parse_biff_chart(stream[chart:end]);parsed['sourceSheet']=name;charts.append(parsed);chart=None
                    depth-=1
                    if depth==0:break
        return charts
    except (OSError,ValueError,struct.error,UnicodeError):
        return []
