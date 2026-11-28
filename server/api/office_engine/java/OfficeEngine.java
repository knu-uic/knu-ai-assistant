// Shared LibreOffice document engine. Uses only the LibreOffice UNO SDK and Java standard library.
import com.sun.star.uno.UnoRuntime;
import com.sun.star.uno.XComponentContext;
import com.sun.star.beans.PropertyValue;
import com.sun.star.beans.XPropertySet;
import com.sun.star.container.XEnumerationAccess;
import com.sun.star.container.XIndexAccess;
import com.sun.star.drawing.*;
import com.sun.star.frame.*;
import com.sun.star.lang.XComponent;
import com.sun.star.lang.XServiceInfo;
import com.sun.star.text.*;
import com.sun.star.table.*;
import java.nio.file.*;
import java.util.*;

public class OfficeEngine {
    static Path assets;
    static XComponentLoader loader;
    static com.sun.star.embed.XStorage currentStorage;
    static int oleNumber;
    static boolean reuseFirstSlide;
    static Object graphicProvider;
    static int images, tables, charts, connectors;
    static int embeddedDepth;
    static final List<String> warnings = new ArrayList<>();
    static final Map<String,String> graphicFiles = new HashMap<>();
    static Object unwrap(Object value){while(value instanceof com.sun.star.uno.Any a)value=a.getObject();return value;}
    static <T> T qi(Class<T> type,Object value){return UnoRuntime.queryInterface(type,unwrap(value));}
    static Map<String,Object> map(Object... items){Map<String,Object> m=new LinkedHashMap<>();for(int i=0;i<items.length;i+=2)m.put((String)items[i],items[i+1]);return m;}
    static PropertyValue pv(String name,Object value){PropertyValue p=new PropertyValue();p.Name=name;p.Value=value;return p;}
    static String json(Object value){
        while(value instanceof com.sun.star.uno.Any a)value=a.getObject();
        if(value==null)return "null";
        if(value instanceof com.sun.star.uno.Enum e)return json(map("unoEnum",e.getClass().getSimpleName(),"value",e.getValue()));
        if(value instanceof Number n)return Double.isFinite(n.doubleValue())?n.toString():"null";
        if(value instanceof Boolean)return value.toString();
        if(value instanceof Map<?,?> m){List<String> p=new ArrayList<>();m.forEach((k,v)->p.add(json(k.toString())+":"+json(v)));return "{"+String.join(",",p)+"}";}
        if(value instanceof Iterable<?> a){List<String> p=new ArrayList<>();a.forEach(v->p.add(json(v)));return "["+String.join(",",p)+"]";}
        if(value.getClass().isArray()){List<String> p=new ArrayList<>();for(int i=0;i<java.lang.reflect.Array.getLength(value);i++)p.add(json(java.lang.reflect.Array.get(value,i)));return "["+String.join(",",p)+"]";}
        StringBuilder s=new StringBuilder("\"");for(char c:value.toString().toCharArray()){switch(c){case '"':s.append("\\\"");break;case '\\':s.append("\\\\");break;case '\n':s.append("\\n");break;case '\r':s.append("\\r");break;case '\t':s.append("\\t");break;default:if(c<32)s.append(String.format("\\u%04x",(int)c));else s.append(c);}}return s.append('"').toString();
    }
    static void phase(String phase){System.err.println(json(map("phase",phase,"nano",System.nanoTime(),"epoch_millis",System.currentTimeMillis())));System.err.flush();}
    static Object prop(Object value,String name){try{XPropertySet p=qi(XPropertySet.class,value);return p!=null&&p.getPropertySetInfo().hasPropertyByName(name)?unwrap(p.getPropertyValue(name)):null;}catch(java.lang.Exception e){return null;}}
    static String text(Object value){try{XTextRange t=qi(XTextRange.class,value);return t==null?"":t.getString();}catch(java.lang.Exception e){return "";}}
    static String id(Object value){while(value instanceof com.sun.star.uno.Any a)value=a.getObject();return value==null?null:UnoRuntime.generateOid(value);}
    static Object point(Object value){return value instanceof com.sun.star.awt.Point p?map("x",p.X,"y",p.Y):null;}
    static Map<String,Object> connection(XShape shape,Object start,Object end){
        List<Object> paths=new ArrayList<>();boolean curved=false;
        Object value=prop(shape,"PolyPolygonBezier");
        if(value instanceof PolyPolygonBezierCoords coordinates){
            for(int i=0;i<coordinates.Coordinates.length;i++){
                List<Object> points=new ArrayList<>();
                for(int j=0;j<coordinates.Coordinates[i].length;j++){
                    points.add(point(coordinates.Coordinates[i][j]));
                    if(coordinates.Flags!=null&&i<coordinates.Flags.length&&j<coordinates.Flags[i].length&&coordinates.Flags[i][j]==PolygonFlags.CONTROL)curved=true;
                }
                paths.add(points);
            }
        }
        return map("start",id(start),"end",id(end),"startMarker",prop(shape,"LineStartName"),"endMarker",prop(shape,"LineEndName"),
            "startPosition",point(prop(shape,"StartPosition")),"endPosition",point(prop(shape,"EndPosition")),"paths",paths,"curved",curved);
    }
    static Object chart(Object model) throws java.lang.Exception {
        com.sun.star.chart2.XChartDocument chart=qi(com.sun.star.chart2.XChartDocument.class,model);
        if(chart==null){
            var legacy=qi(com.sun.star.chart.XChartDocument.class,model);
            if(legacy==null)return null;
            charts++;var data=qi(com.sun.star.chart.XChartDataArray.class,legacy.getData());
            return map("api","chart1","data",data==null?null:data.getData(),"rows",data==null?null:data.getRowDescriptions(),"columns",data==null?null:data.getColumnDescriptions());
        }
        charts++;
        List<Object> series=new ArrayList<>(),axes=new ArrayList<>();
        com.sun.star.chart2.XTitled titled=qi(com.sun.star.chart2.XTitled.class,model);
        StringBuilder title=new StringBuilder();
        if(titled!=null&&titled.getTitleObject()!=null)for(var t:titled.getTitleObject().getText())title.append(t.getString());
        var coordinates=qi(com.sun.star.chart2.XCoordinateSystemContainer.class,chart.getFirstDiagram());
        if(coordinates!=null)for(var coordinate:coordinates.getCoordinateSystems()){
            for(int dim=0;dim<coordinate.getDimension();dim++)try{
                var axis=coordinate.getAxisByDimension(dim,0);var scale=axis.getScaleData();var categories=scale.Categories;
                var axisTitle=qi(com.sun.star.chart2.XTitled.class,axis);StringBuilder label=new StringBuilder();
                if(axisTitle!=null&&axisTitle.getTitleObject()!=null)for(var t:axisTitle.getTitleObject().getText())label.append(t.getString());
                axes.add(map("dimension",dim,"label",label.toString(),"categories",categories==null||categories.getValues()==null?null:categories.getValues().getData()));
            }catch(java.lang.Exception ignored){}
            var types=qi(com.sun.star.chart2.XChartTypeContainer.class,coordinate);
            if(types==null)continue;
            for(var type:types.getChartTypes()){
                var container=qi(com.sun.star.chart2.XDataSeriesContainer.class,type);
                if(container==null)continue;
                for(var entry:container.getDataSeries()){
                    var source=qi(com.sun.star.chart2.data.XDataSource.class,entry);List<Object> fields=new ArrayList<>();
                    if(source!=null)for(var field:source.getDataSequences()){
                        var values=field.getValues();var label=field.getLabel();
                        fields.add(map("role",prop(values,"Role"),"label",label==null?null:label.getData(),
                            "data",values==null?null:values.getData(),"reference",values==null?null:values.getSourceRangeRepresentation()));
                    }
                    List<Object> errorBars=new ArrayList<>();
                    for(String direction:List.of("ErrorBarX","ErrorBarY")){
                        Object error=prop(entry,direction);if(error==null)continue;
                        var errorSource=qi(com.sun.star.chart2.data.XDataSource.class,error);List<Object> sequences=new ArrayList<>();
                        if(errorSource!=null)for(var field:errorSource.getDataSequences()){
                            var values=field.getValues();if(values!=null)sequences.add(map("role",prop(values,"Role"),"data",values.getData(),"reference",values.getSourceRangeRepresentation()));
                        }
                        errorBars.add(map("direction",direction,"style",prop(error,"ErrorBarStyle"),"positive",prop(error,"PositiveError"),"negative",prop(error,"NegativeError"),"showPositive",prop(error,"ShowPositiveError"),"showNegative",prop(error,"ShowNegativeError"),"fields",sequences));
                    }
                    series.add(map("type",type.getChartType(),"fields",fields,"errorBars",errorBars));
                }
            }
        }
        return map("api","chart2","title",title.toString(),"series",series,"axes",axes);
    }
    static Object table(Object model) throws java.lang.Exception {
        XTable t=qi(XTable.class,model);if(t==null)return null;tables++;
        int rows=t.getRows().getCount(),cols=t.getColumns().getCount();List<Object> cells=new ArrayList<>();
        for(int r=0;r<rows;r++)for(int c=0;c<cols;c++){
            Object cell=t.getCellByPosition(c,r);XMergeableCell merged=qi(XMergeableCell.class,cell);
            if(merged!=null&&merged.isMerged())continue;
            cells.add(map("row",r,"column",c,"rowSpan",merged==null?1:merged.getRowSpan(),
                "columnSpan",merged==null?1:merged.getColumnSpan(),"text",text(cell)));
        }
        return map("rows",rows,"columns",cols,"cells",cells);
    }
    static void shapes(XShapes group,String prefix,List<Object> result,int depth) throws java.lang.Exception {
        if(depth>64){warnings.add("group_depth_limit");return;}
        for(int i=0;i<group.getCount();i++){
            XShape shape=qi(XShape.class,group.getByIndex(i));String path=prefix+(i+1);var p=shape.getPosition();var s=shape.getSize();
            Map<String,Object> item=map("id",path,"path",path,"type",shape.getShapeType(),"text",text(shape),
                "bbox",map("x",p.X,"y",p.Y,"width",s.Width,"height",s.Height,"unit","1/100mm"));
            Object start=prop(shape,"StartShape"),end=prop(shape,"EndShape");
            item.put("unoId",id(shape));
            if(shape.getShapeType().contains("Connector")){connectors++;item.put("connection",connection(shape,start,end));}
            Object model=prop(shape,"Model");Object table=table(model);if(table!=null)item.put("table",table);
            Object chart=null;
            try{chart=chart(model);}catch(java.lang.Exception error){item.put("chartError",error.toString());}
            if(chart!=null)item.put("chart",chart);
            else if(shape.getShapeType().contains("OLE")){
                Object embedded=null;try{var supplier=qi(com.sun.star.document.XEmbeddedObjectSupplier.class,shape);if(supplier!=null)embedded=supplier.getEmbeddedObject();chart=chart(embedded);}catch(java.lang.Exception error){item.put("embeddedError",error.toString());}
                if(chart!=null)item.put("chart",chart);
                else {lastForeignPath=null;Object nested=nestedModel(model!=null?model:embedded);if(nested!=null)item.put("embeddedDocument",nested);
                    else {
                        try{Object fallback=foreignModel(shape);if(fallback!=null)item.put("embeddedDocument",fallback);}
                        catch(java.lang.Exception error){item.put("embeddedOpenError",error.toString());}
                    }
                    item.put("ole",map("classId",prop(shape,"CLSID"),"persistName",prop(shape,"PersistName"),"modelImplementation",implementation(model),"embeddedImplementation",implementation(embedded),"path",lastForeignPath));}
            }
            Object graphic=prop(shape,"Graphic");
            if(graphic!=null&&qi(com.sun.star.graphic.XGraphic.class,graphic)!=null){
                images++;String key=String.valueOf(prop(shape,"GraphicObjectUniqueID"));if(key.equals("null")||key.isEmpty())key=id(graphic);
                String filename=graphicFiles.get(key);
                if(filename==null){filename="graphic-"+images+".png";var provider=qi(com.sun.star.graphic.XGraphicProvider.class,graphicProvider);
                    provider.storeGraphic(qi(com.sun.star.graphic.XGraphic.class,graphic),new PropertyValue[]{pv("URL",assets.resolve(filename).toUri().toString()),pv("MimeType","image/png")});graphicFiles.put(key,filename);}
                item.put("image",filename);
            }
            result.add(item);
            XShapes child=qi(XShapes.class,shape);if(child!=null)shapes(child,path+".",result,depth+1);
        }
    }
    static String lastForeignPath;
    static String implementation(Object model){var service=qi(XServiceInfo.class,model);return service==null?null:service.getImplementationName();}
    static Object foreignModel(Object shape) throws java.lang.Exception {
        lastForeignPath=null;
        if(currentStorage==null||embeddedDepth>=2)return null;
        Object nameValue=prop(shape,"PersistName");
        if(nameValue==null){var supplier=qi(com.sun.star.document.XEmbeddedObjectSupplier2.class,shape);
            if(supplier!=null){var object=supplier.getExtendedControlOverEmbeddedObject();var persist=qi(com.sun.star.embed.XEmbedPersist.class,object);if(persist!=null)nameValue=persist.getEntryName();}}
        String name=String.valueOf(nameValue);
        if(!currentStorage.hasByName(name)||!currentStorage.isStreamElement(name))return null;
        // Embedded models hold the original entry open. Clone its committed
        // stream instead of trying to acquire a second stream handle.
        var stream=currentStorage.cloneStreamElement(name);
        String file="embedded-"+(++oleNumber)+".bin";Path path=assets.resolve(file);long size=0;
        try(var output=Files.newOutputStream(path)){
            var input=stream.getInputStream();byte[][] chunk=new byte[1][];int count;
            while((count=input.readBytes(chunk,65536))>0){size+=count;if(size>64L*1024*1024)throw new java.io.IOException("Embedded object exceeds 64 MiB");output.write(chunk[0],0,count);}
        }finally{qi(XComponent.class,stream).dispose();}
        lastForeignPath=file;
        if(size<=1536)return null; // Empty original CFB storage; keep bytes, do not invent data.
        XComponent component=null;
        try{
            component=load(path,true);
            if(component==null)return null;
            Object nested=nestedModel(component);
            if(nested instanceof Map<?,?> m&&m.get("type").equals("embedded-calc")){
                var sheets=(List<Map<String,Object>>)m.get("sheets");
                if(sheets.stream().allMatch(s->((List<?>)s.get("cells")).isEmpty()&&((List<?>)s.get("charts")).isEmpty()))return null;
            }
            return nested;
        }finally{if(component!=null)component.dispose();lastForeignPath=file;}
    }
    static Object nestedModel(Object model) throws java.lang.Exception {
        var previous=currentStorage;var stored=qi(com.sun.star.document.XStorageBasedDocument.class,model);
        if(stored!=null)try{currentStorage=stored.getDocumentStorage();}catch(java.lang.Exception ignored){}
        try{return nestedDocument(model);}finally{currentStorage=previous;}
    }
    static Object nestedDocument(Object model) throws java.lang.Exception {
        if(model==null)return null;if(embeddedDepth>=2){warnings.add("embedded_depth_limit");return null;}
        embeddedDepth++;
        try{
            if(qi(com.sun.star.sheet.XSpreadsheetDocument.class,model)!=null){var result=calc(model);result.put("type","embedded-calc");return result;}
            var word=qi(XTextDocument.class,model);if(word!=null)return map("type","embedded-writer","blocks",writerContent(word),"objects",wordObjects(word));
            var supplier=qi(XDrawPagesSupplier.class,model);if(supplier!=null){List<Object> pages=new ArrayList<>();var index=supplier.getDrawPages();for(int i=0;i<index.getCount();i++){List<Object> items=new ArrayList<>();shapes(qi(XShapes.class,index.getByIndex(i)),"",items,0);pages.add(map("slide",i+1,"shapes",items));}return map("type","embedded-impress","slides",pages);}
            return null;
        }finally{embeddedDepth--;}
    }
    static List<Object> wordHeaders(XTextDocument document) throws java.lang.Exception {
        List<Object> result=new ArrayList<>();var styles=qi(com.sun.star.style.XStyleFamiliesSupplier.class,document).getStyleFamilies();var pages=qi(com.sun.star.container.XNameAccess.class,styles.getByName("PageStyles"));
        for(String name:pages.getElementNames()){
            Object page=pages.getByName(name);Set<String> seen=new HashSet<>();
            for(String key:List.of("HeaderText","HeaderTextLeft","HeaderTextRight","HeaderTextFirst","FooterText","FooterTextLeft","FooterTextRight","FooterTextFirst")){
                String value=text(prop(page,key));if(!value.isBlank()&&seen.add(value))result.add(map("style",name,"kind",key,"text",value));
            }
        }
        return result;
    }
    static List<Object> wordObjects(XTextDocument document) throws java.lang.Exception {
        List<Object> result=new ArrayList<>();
        var graphics=qi(XTextGraphicObjectsSupplier.class,document);
        if(graphics!=null)for(String name:graphics.getGraphicObjects().getElementNames()){
            Object obj=graphics.getGraphicObjects().getByName(name);Object graphic=prop(obj,"Graphic");
            Map<String,Object> item=map("type","image","name",name,"anchorType",prop(obj,"AnchorType"));
            if(qi(com.sun.star.graphic.XGraphic.class,graphic)!=null){String file="writer-image-"+(++images)+".png";qi(com.sun.star.graphic.XGraphicProvider.class,graphicProvider).storeGraphic(qi(com.sun.star.graphic.XGraphic.class,graphic),new PropertyValue[]{pv("URL",assets.resolve(file).toUri().toString()),pv("MimeType","image/png")});item.put("image",file);}
            result.add(item);
        }
        var embedded=qi(XTextEmbeddedObjectsSupplier.class,document);
        if(embedded!=null)for(String name:embedded.getEmbeddedObjects().getElementNames()){
            Object obj=embedded.getEmbeddedObjects().getByName(name);Object model=prop(obj,"Model");Object parsed=chart(model);
            if(parsed==null){var supplier=qi(com.sun.star.document.XEmbeddedObjectSupplier.class,obj);try{if(supplier!=null)parsed=chart(supplier.getEmbeddedObject());}catch(java.lang.Exception error){warnings.add("word_ole_component:"+error);}}
            lastForeignPath=null;Object nested=parsed==null?nestedModel(model):null;
            if(parsed==null&&nested==null)try{nested=foreignModel(obj);}catch(java.lang.Exception error){warnings.add("word_embedded_open_failed:"+name);}
            if(parsed==null&&nested==null)warnings.add("word_ole_native_data_unavailable:"+name);
            result.add(map("type","embedded","name",name,"chart",parsed,"embeddedDocument",nested,"classId",prop(obj,"CLSID"),"modelImplementation",implementation(model),"ole",map("path",lastForeignPath)));
        }
        return result;
    }
    static List<Object> writerContent(XTextDocument document) throws java.lang.Exception {
        List<Object> result=new ArrayList<>();var enumeration=qi(XEnumerationAccess.class,document.getText()).createEnumeration();int number=0;
        while(enumeration.hasMoreElements()){
            Object element=enumeration.nextElement();Map<String,Object> item=map("unit",++number,"type","paragraph","text",text(element));
            XTextTable table=qi(XTextTable.class,element);
            if(table!=null){tables++;List<Object> cells=new ArrayList<>();for(String name:table.getCellNames())cells.add(map("name",name,"text",text(table.getCellByName(name)),"rowSpanProperty",prop(table.getCellByName(name),"RowSpan")));
                Integer rows=null,cols=null;try{rows=table.getRows().getCount();cols=table.getColumns().getCount();}catch(java.lang.Exception error){warnings.add("complex_writer_table_dimensions:"+error.getMessage());}
                item=map("unit",number,"type","table","rows",rows,"columns",cols,"cells",cells);}
            result.add(item);
        }
        return result;
    }
    static Map<String,Object> calc(Object document) throws java.lang.Exception {
        var sheets=qi(com.sun.star.sheet.XSpreadsheetDocument.class,document).getSheets();List<Object> output=new ArrayList<>();
        var formats=qi(com.sun.star.util.XNumberFormatsSupplier.class,document).getNumberFormats();
        for(String name:sheets.getElementNames()){
            var sheet=qi(com.sun.star.sheet.XSpreadsheet.class,sheets.getByName(name));var cursor=sheet.createCursor();var used=qi(com.sun.star.sheet.XUsedAreaCursor.class,cursor);used.gotoEndOfUsedArea(true);
            var area=qi(com.sun.star.sheet.XCellRangeAddressable.class,cursor).getRangeAddress();long count=(long)(area.EndColumn+1)*(area.EndRow+1);
            if(count>2000000)throw new java.io.IOException("Office used range exceeds 2,000,000 cells: "+count);
            List<Object> cells=new ArrayList<>(),merges=new ArrayList<>(),sheetCharts=new ArrayList<>();Set<String> merged=new HashSet<>();
            for(int row=0;row<=area.EndRow;row++)for(int col=0;col<=area.EndColumn;col++){
                var cell=sheet.getCellByPosition(col,row);String formula=cell.getFormula();if(cell.getType()==CellContentType.EMPTY&&formula.isEmpty())continue;
                Object format=prop(cell,"NumberFormat");Integer formatType=null;Object formatCode=null;
                if(format instanceof Number n){var f=formats.getByKey(n.intValue());Object t=prop(f,"Type");if(t instanceof Number q)formatType=q.intValue();formatCode=prop(f,"FormatString");}
                String type=cell.getType()==CellContentType.EMPTY?"blank":cell.getType()==CellContentType.TEXT?"text":cell.getType()==CellContentType.VALUE?"number":"formula";String kind=type;
                if(formatType!=null&&(formatType&com.sun.star.util.NumberFormat.LOGICAL)!=0)kind="boolean";
                else if(formatType!=null&&(formatType&com.sun.star.util.NumberFormat.DATE)!=0)kind="date";
                else if(formatType!=null&&(formatType&com.sun.star.util.NumberFormat.TIME)!=0)kind="time";
                cells.add(map("row",row,"column",col,"kind",kind,"unoType",type,"text",text(cell),"formula",formula,"numericValue",cell.getValue(),"error",cell.getError(),"formulaResultType2",prop(cell,"FormulaResultType2"),"formatType",formatType,"format",formatCode));
                var merge=sheet.createCursorByRange(qi(com.sun.star.sheet.XSheetCellRange.class,sheet.getCellRangeByPosition(col,row,col,row)));merge.collapseToMergedArea();var m=qi(com.sun.star.sheet.XCellRangeAddressable.class,merge).getRangeAddress();
                if(m.EndRow>m.StartRow||m.EndColumn>m.StartColumn){String key=m.StartColumn+":"+m.StartRow+":"+m.EndColumn+":"+m.EndRow;if(merged.add(key))merges.add(map("startRow",m.StartRow,"startColumn",m.StartColumn,"endRow",m.EndRow,"endColumn",m.EndColumn));}
            }
            var chartsSupplier=qi(com.sun.star.table.XTableChartsSupplier.class,sheet);
            if(chartsSupplier!=null){var tableCharts=chartsSupplier.getCharts();for(String chartName:tableCharts.getElementNames()){
                Object obj=tableCharts.getByName(chartName);var supplier=qi(com.sun.star.document.XEmbeddedObjectSupplier.class,obj);Object model=supplier==null?null:supplier.getEmbeddedObject();sheetCharts.add(map("name",chartName,"data",chart(model)));
            }}
            List<Object> drawings=new ArrayList<>();var drawing=qi(XDrawPageSupplier.class,sheet);if(drawing!=null)shapes(qi(XShapes.class,drawing.getDrawPage()),"",drawings,0);
            output.add(map("name",name,"visible",prop(sheet,"IsVisible"),"endRow",area.EndRow,"endColumn",area.EndColumn,"cells",cells,"merges",merges,"charts",sheetCharts,"drawings",drawings));
        }
        String active=null;try{var controller=qi(XModel.class,document).getCurrentController();var view=qi(com.sun.star.sheet.XSpreadsheetView.class,controller);if(view!=null)active=qi(com.sun.star.container.XNamed.class,view.getActiveSheet()).getName();}catch(java.lang.Exception ignored){}
        if(active==null){
            var saved=qi(com.sun.star.document.XViewDataSupplier.class,document);
            if(saved!=null&&saved.getViewData()!=null){var views=saved.getViewData();for(int i=0;i<views.getCount()&&active==null;i++){
                Object entry=views.getByIndex(i);while(entry instanceof com.sun.star.uno.Any a)entry=a.getObject();
                if(entry instanceof PropertyValue[] values)for(var value:values)if(value.Name.equals("ActiveTable"))active=String.valueOf(value.Value);
            }}
        }
        return map("sheets",output,"activeSheet",active);
    }

    static XComponent load(Path path,boolean readonly) throws java.lang.Exception {
        return loader.loadComponentFromURL(path.toUri().toString(),"_blank",0,new PropertyValue[]{pv("Hidden",true),pv("ReadOnly",readonly),
            pv("MacroExecutionMode",com.sun.star.document.MacroExecMode.NEVER_EXECUTE),pv("UpdateDocMode",com.sun.star.document.UpdateDocMode.NO_UPDATE)});
    }
    static Map<String,Object> extract(XComponent document,boolean pdf) throws java.lang.Exception {
        var storage=qi(com.sun.star.document.XStorageBasedDocument.class,document);currentStorage=storage==null?null:storage.getDocumentStorage();
        var word=qi(XTextDocument.class,document);var spreadsheet=qi(com.sun.star.sheet.XSpreadsheetDocument.class,document);
        var slides=word==null&&spreadsheet==null?qi(XDrawPagesSupplier.class,document):null;
        Map<String,Object> data;String flatFilter,flatExt,pdfFilter;
        if(word!=null){
            data=map("type","writer","blocks",writerContent(word),"headersFooters",wordHeaders(word),"objects",wordObjects(word));
            flatFilter="OpenDocument Text Flat XML";flatExt="fodt";pdfFilter="writer_pdf_Export";
        }else if(spreadsheet!=null){
            data=calc(document);data.put("type","calc");flatFilter="OpenDocument Spreadsheet Flat XML";flatExt="fods";pdfFilter="calc_pdf_Export";
        }else if(slides!=null){
            List<Object> pages=new ArrayList<>();var index=slides.getDrawPages();
            for(int i=0;i<index.getCount();i++){
                Object page=index.getByIndex(i);List<Object> items=new ArrayList<>();shapes(qi(XShapes.class,page),"",items,0);
                pages.add(map("slide",i+1,"name",prop(page,"Name"),"width",prop(page,"Width"),"height",prop(page,"Height"),"shapes",items));
            }
            data=map("type","impress","slides",pages);flatFilter="OpenDocument Presentation Flat XML";flatExt="fodp";pdfFilter="impress_pdf_Export";
        }else throw new java.io.IOException("Unsupported Office component: "+implementation(document));
        var store=qi(XStorable.class,document);
        store.storeToURL(assets.resolve("structure."+flatExt).toUri().toString(),new PropertyValue[]{pv("FilterName",flatFilter),pv("Overwrite",true)});
        if(pdf)store.storeToURL(assets.resolve("view.pdf").toUri().toString(),new PropertyValue[]{pv("FilterName",pdfFilter),pv("Overwrite",true),
            pv("FilterData",new PropertyValue[]{pv("ExportHiddenSlides",true),pv("ExportNotesPages",false),pv("IsSkipEmptyPages",false)})});
        data.put("warnings",new ArrayList<>(warnings));data.put("summary",map("images",images,"tables",tables,"charts",charts,"connectors",connectors));
        return data;
    }
    static String value(org.w3c.dom.Element element,String name,String fallback){
        var nodes=element.getElementsByTagName(name);return nodes.getLength()==0?fallback:nodes.item(0).getTextContent();
    }
    static int integer(org.w3c.dom.Element e,String name,int fallback){return Integer.parseInt(value(e,name,Integer.toString(fallback)));}
    static double number(org.w3c.dom.Element e,String name,double fallback){return Double.parseDouble(value(e,name,Double.toString(fallback)));}
    static List<String> list(org.w3c.dom.Element e,String name){
        var nodes=e.getElementsByTagName(name);List<String> result=new ArrayList<>();
        if(nodes.getLength()>0){var values=((org.w3c.dom.Element)nodes.item(0)).getElementsByTagName("item");for(int i=0;i<values.getLength();i++)result.add(values.item(i).getTextContent());}return result;
    }
    static List<List<String>> rows(org.w3c.dom.Element e){
        var fields=e.getElementsByTagName("rows");List<List<String>> result=new ArrayList<>();
        if(fields.getLength()>0){var items=((org.w3c.dom.Element)fields.item(0)).getElementsByTagName("item");for(int i=0;i<items.getLength();i++){
            var cells=((org.w3c.dom.Element)items.item(i)).getElementsByTagName("cell");List<String> row=new ArrayList<>();for(int j=0;j<cells.getLength();j++)row.add(cells.item(j).getTextContent());result.add(row);
        }}return result;
    }
    static Object slide(XComponent document,int number) throws java.lang.Exception {
        var pages=qi(XDrawPagesSupplier.class,document).getDrawPages();if(number<1||number>pages.getCount())throw new IllegalArgumentException("Slide number is out of range");return pages.getByIndex(number-1);
    }
    static Object shape(Object page,String path) throws java.lang.Exception {
        Object current=page;for(String part:path.split("\\.")){var items=qi(XShapes.class,current);int index=Integer.parseInt(part)-1;if(items==null||index<0||index>=items.getCount())throw new IllegalArgumentException("Unknown shape path");current=items.getByIndex(index);}return current;
    }
    static Object sheet(XComponent document,String name) throws java.lang.Exception {
        var sheets=qi(com.sun.star.sheet.XSpreadsheetDocument.class,document).getSheets();
        if(!sheets.hasByName(name))throw new IllegalArgumentException("Unknown sheet: "+name);return sheets.getByName(name);
    }
    static void set(Object obj,String name,Object value) throws java.lang.Exception {qi(XPropertySet.class,obj).setPropertyValue(name,value);}
    static Object textbox(XComponent document,Object page,String text,org.w3c.dom.Element operation) throws java.lang.Exception {
        Object obj=qi(com.sun.star.lang.XMultiServiceFactory.class,document).createInstance("com.sun.star.drawing.TextShape");var sh=qi(XShape.class,obj);
        sh.setPosition(new com.sun.star.awt.Point((int)(number(operation,"xMm",20)*100),(int)(number(operation,"yMm",20)*100)));
        sh.setSize(new com.sun.star.awt.Size((int)(number(operation,"widthMm",220)*100),(int)(number(operation,"heightMm",30)*100)));
        qi(XShapes.class,page).add(sh);qi(XTextRange.class,obj).setString(text);return obj;
    }
    static void chartData(Object model,org.w3c.dom.Element operation) throws java.lang.Exception {
        var legacy=qi(com.sun.star.chart.XChartDocument.class,model);if(legacy==null)throw new IllegalArgumentException("Target has no editable native chart model");
        var data=qi(com.sun.star.chart.XChartDataArray.class,legacy.getData());var values=list(operation,"values");var categories=list(operation,"categories");
        if(values.isEmpty()||(!categories.isEmpty()&&categories.size()!=values.size()))throw new IllegalArgumentException("Chart values/categories do not match");
        double[][] matrix=new double[values.size()][1];for(int i=0;i<values.size();i++)matrix[i][0]=Double.parseDouble(values.get(i));data.setData(matrix);
        if(!categories.isEmpty())data.setRowDescriptions(categories.toArray(String[]::new));data.setColumnDescriptions(new String[]{value(operation,"seriesName","Series 1")});
    }
    static void apply(XComponent document,org.w3c.dom.Element operation) throws java.lang.Exception {
        String op=value(operation,"op","");
        switch(op){
            case "append_paragraph":{
                var doc=qi(XTextDocument.class,document);if(doc==null)throw new IllegalArgumentException("append_paragraph requires Writer");
                var cursor=doc.getText().createTextCursor();cursor.gotoEnd(false);doc.getText().insertString(cursor,(doc.getText().getString().isEmpty()?"":"\n")+value(operation,"text",""),false);break;
            }
            case "replace_text":{
                var replace=qi(com.sun.star.util.XReplaceable.class,document);if(replace==null)throw new IllegalArgumentException("Use set_text for presentation objects");
                var descriptor=replace.createReplaceDescriptor();descriptor.setSearchString(value(operation,"find",""));descriptor.setReplaceString(value(operation,"replacement",""));
                set(descriptor,"SearchRegularExpression",false);set(descriptor,"SearchCaseSensitive",true);
                int count=replace.replaceAll(descriptor);if(count==0)throw new IllegalArgumentException("Text to replace was not found");break;
            }
            case "add_sheet":{
                var sheets=qi(com.sun.star.sheet.XSpreadsheetDocument.class,document).getSheets();sheets.insertNewByName(value(operation,"sheet","Sheet"),(short)sheets.getElementNames().length);break;
            }
            case "rename_sheet":qi(com.sun.star.container.XNamed.class,sheet(document,value(operation,"sheet","Sheet1"))).setName(value(operation,"name","Sheet1"));break;
            case "set_cell":{
                String name=value(operation,"sheet","Sheet1"),address=value(operation,"cell","A1"),type=value(operation,"valueType","text"),val=value(operation,"value","");
                var range=qi(com.sun.star.sheet.XSpreadsheet.class,sheet(document,name)).getCellRangeByName(address);var cell=range.getCellByPosition(0,0);
                switch(type){
                    case "formula":cell.setFormula(val);break;
                    case "number":cell.setValue(Double.parseDouble(val));break;
                    case "boolean":{
                        cell.setValue(Boolean.parseBoolean(val)?1:0);var formats=qi(com.sun.star.util.XNumberFormatsSupplier.class,document).getNumberFormats();
                        var types=qi(com.sun.star.util.XNumberFormatTypes.class,formats);set(cell,"NumberFormat",types.getStandardFormat(com.sun.star.util.NumberFormat.LOGICAL,new com.sun.star.lang.Locale("en","US","")));break;
                    }
                    case "date":{
                        var date=java.time.LocalDate.parse(val);
                        var settings=qi(com.sun.star.util.XNumberFormatsSupplier.class,document).getNumberFormatSettings();
                        var nullDate=(com.sun.star.util.Date)prop(settings,"NullDate");
                        var epoch=java.time.LocalDate.of(nullDate.Year,nullDate.Month,nullDate.Day);
                        cell.setValue(java.time.temporal.ChronoUnit.DAYS.between(epoch,date));
                        var formats=qi(com.sun.star.util.XNumberFormatsSupplier.class,document).getNumberFormats();var locale=new com.sun.star.lang.Locale("en","US","");int key=formats.queryKey("YYYY-MM-DD",locale,true);if(key<0)key=formats.addNew("YYYY-MM-DD",locale);set(cell,"NumberFormat",key);break;
                    }
                    case "text":qi(XTextRange.class,cell).setString(val);break;
                    default:throw new IllegalArgumentException("Unsupported cell value type");
                }break;
            }
            case "set_text":{
                Object target=shape(slide(document,integer(operation,"slide",1)),value(operation,"shape","1"));var text=qi(XTextRange.class,target);if(text==null)throw new IllegalArgumentException("Target is not a text shape");text.setString(value(operation,"text",""));break;
            }
            case "set_paragraph":{
                var doc=qi(XTextDocument.class,document);if(doc==null)throw new IllegalArgumentException("set_paragraph requires Writer");
                var sequence=qi(XEnumerationAccess.class,doc.getText()).createEnumeration();int target=integer(operation,"unit",-1),index=0;Object paragraph=null;
                while(sequence.hasMoreElements()){Object obj=sequence.nextElement();if(++index==target){paragraph=obj;break;}}
                if(paragraph==null||qi(XTextTable.class,paragraph)!=null||qi(XTextRange.class,paragraph)==null)throw new IllegalArgumentException("Inspected unit is not an editable paragraph");
                qi(XTextRange.class,paragraph).setString(value(operation,"text",""));break;
            }
            case "add_slide":{
                var pages=qi(XDrawPagesSupplier.class,document).getDrawPages();Object page;
                if(reuseFirstSlide){page=pages.getByIndex(0);reuseFirstSlide=false;var shapes=qi(XShapes.class,page);while(shapes.getCount()>0)shapes.remove(qi(XShape.class,shapes.getByIndex(0)));}
                else page=pages.insertNewByIndex(pages.getCount());
                String text=value(operation,"text",value(operation,"title",""));if(!text.isEmpty())textbox(document,page,text,operation);break;
            }
            case "add_textbox":textbox(document,slide(document,integer(operation,"slide",1)),value(operation,"text",""),operation);break;
            case "add_table":{
                var matrix=rows(operation);if(matrix.isEmpty())throw new IllegalArgumentException("Empty table");int columns=matrix.stream().mapToInt(List::size).max().orElseThrow();
                var doc=qi(XTextDocument.class,document);if(doc==null)throw new IllegalArgumentException("add_table requires Writer");
                Object obj=qi(com.sun.star.lang.XMultiServiceFactory.class,document).createInstance("com.sun.star.text.TextTable");var table=qi(XTextTable.class,obj);table.initialize(matrix.size(),columns);
                var cursor=doc.getText().createTextCursor();cursor.gotoEnd(false);doc.getText().insertTextContent(cursor,qi(XTextContent.class,obj),false);
                for(int r=0;r<matrix.size();r++)for(int c=0;c<matrix.get(r).size();c++)qi(XTextRange.class,table.getCellByName(column(c)+(r+1))).setString(matrix.get(r).get(c));break;
            }
            case "add_chart":{
                var sheets=qi(com.sun.star.sheet.XSpreadsheetDocument.class,document);Object page;
                Object model;
                if(sheets!=null){
                    var sh=qi(com.sun.star.sheet.XSpreadsheet.class,sheet(document,value(operation,"sheet","Sheet1")));
                    var range=qi(com.sun.star.sheet.XCellRangeAddressable.class,sh.getCellRangeByName(value(operation,"range","A1:B4"))).getRangeAddress();
                    var charts=qi(com.sun.star.table.XTableChartsSupplier.class,sh).getCharts();String name=value(operation,"name","Chart 1");
                    charts.addNewByName(name,new com.sun.star.awt.Rectangle(1000,1000,16000,9000),new com.sun.star.table.CellRangeAddress[]{range},true,true);
                    model=qi(com.sun.star.document.XEmbeddedObjectSupplier.class,charts.getByName(name)).getEmbeddedObject();
                }else{
                    page=slide(document,integer(operation,"slide",1));Object obj=qi(com.sun.star.lang.XMultiServiceFactory.class,document).createInstance("com.sun.star.drawing.OLE2Shape");var shape=qi(XShape.class,obj);
                    shape.setPosition(new com.sun.star.awt.Point(2000,4000));shape.setSize(new com.sun.star.awt.Size(20000,10000));qi(XShapes.class,page).add(shape);
                    set(obj,"CLSID","12DCAE26-281F-416F-a234-c3086127382e");model=prop(obj,"Model");
                }
                if(!list(operation,"values").isEmpty())chartData(model,operation);break;
            }
            case "set_chart_values":{
                Object model;
                if(qi(com.sun.star.sheet.XSpreadsheetDocument.class,document)!=null){
                    var charts=qi(com.sun.star.table.XTableChartsSupplier.class,sheet(document,value(operation,"sheet","Sheet1"))).getCharts();model=qi(com.sun.star.document.XEmbeddedObjectSupplier.class,charts.getByName(value(operation,"name","Chart 1"))).getEmbeddedObject();
                }else model=prop(shape(slide(document,integer(operation,"slide",1)),value(operation,"shape","1")),"Model");
                chartData(model,operation);break;
            }
            default:throw new IllegalArgumentException("Unsupported Office operation: "+op);
        }
    }
    static String column(int index){StringBuilder result=new StringBuilder();for(index++;index>0;index=(index-1)/26)result.insert(0,(char)('A'+(index-1)%26));return result.toString();}
    static String filter(Path target){
        String suffix=target.getFileName().toString().toLowerCase(Locale.ROOT);return switch(suffix.substring(suffix.lastIndexOf('.')+1)){
            case "docx"->"Office Open XML Text";case "doc"->"MS Word 97";case "xlsx"->"Calc MS Excel 2007 XML";case "xls"->"MS Excel 97";
            case "pptx"->"Impress MS PowerPoint 2007 XML";case "ppt"->"MS PowerPoint 97";case "odt"->"writer8";case "ods"->"calc8";case "odp"->"impress8";
            default->throw new IllegalArgumentException("Unsupported Office output extension");
        };
    }
    public static void main(String[] args){try{run(args);System.exit(0);}catch(Throwable error){error.printStackTrace();System.exit(1);}}
    static void run(String[] args) throws java.lang.Exception {
        var factory=javax.xml.parsers.DocumentBuilderFactory.newInstance();factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities",false);factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        var request=factory.newDocumentBuilder().parse(Path.of(args[1]).toFile()).getDocumentElement();assets=Path.of(request.getAttribute("output"));Files.createDirectories(assets);
        var local=com.sun.star.comp.helper.Bootstrap.createInitialComponentContext((Map<String,Object>)null);var resolver=com.sun.star.bridge.UnoUrlResolver.create(local);Object remote=null;long deadline=System.nanoTime()+30_000_000_000L;
        while(remote==null)try{remote=resolver.resolve(args[0]);}catch(java.lang.Exception error){if(System.nanoTime()>deadline)throw error;Thread.sleep(50);}
        var context=qi(XComponentContext.class,remote);var manager=context.getServiceManager();graphicProvider=manager.createInstanceWithContext("com.sun.star.graphic.GraphicProvider",context);
        var configProvider=qi(com.sun.star.lang.XMultiServiceFactory.class,manager.createInstanceWithContext("com.sun.star.configuration.ConfigurationProvider",context));
        Object config=configProvider.createInstanceWithArguments("com.sun.star.configuration.ConfigurationUpdateAccess",new Object[]{pv("nodepath","/org.openoffice.Office.Common/Filter/Microsoft/Import")});
        // Preserve foreign Excel OLE bytes. Read their data through a separate
        // Calc model so import cannot discard saved error bars or trend metadata.
        set(config,"ExcelToCalc",false);qi(com.sun.star.util.XChangesBatch.class,config).commitChanges();
        Object desktop=manager.createInstanceWithContext("com.sun.star.frame.Desktop",context);loader=qi(XComponentLoader.class,desktop);XComponent document=null;
        try{
            String operation=request.getAttribute("operation");
            if(operation.equals("create")){
                String kind=request.getAttribute("documentType");String url=kind.equals("writer")?"private:factory/swriter":kind.equals("calc")?"private:factory/scalc":"private:factory/simpress";
                document=loader.loadComponentFromURL(url,"_blank",0,new PropertyValue[]{pv("Hidden",true),pv("MacroExecutionMode",com.sun.star.document.MacroExecMode.NEVER_EXECUTE)});
                if(kind.equals("impress")){var pages=qi(XDrawPagesSupplier.class,document).getDrawPages();while(pages.getCount()>1)pages.remove(qi(XDrawPage.class,pages.getByIndex(pages.getCount()-1)));reuseFirstSlide=pages.getCount()==1;}
            }else document=load(Path.of(request.getAttribute("source")),!operation.equals("edit"));
            if(document==null)throw new java.io.IOException("LibreOffice returned no document");
            if(operation.equals("edit")||operation.equals("create")){
                var operations=request.getElementsByTagName("operation");for(int i=0;i<operations.getLength();i++)apply(document,(org.w3c.dom.Element)operations.item(i));
                var calc=qi(com.sun.star.sheet.XCalculatable.class,document);if(calc!=null)calc.calculateAll();
                Path target=Path.of(request.getAttribute("target"));qi(XStorable.class,document).storeToURL(target.toUri().toString(),new PropertyValue[]{pv("FilterName",filter(target)),pv("Overwrite",false)});
                document.dispose();document=load(target,true);if(document==null)throw new java.io.IOException("Saved Office file could not be reopened");
            }
            Map<String,Object> data;
            if(operation.equals("sheets"))data=map("sheet_names",qi(com.sun.star.sheet.XSpreadsheetDocument.class,document).getSheets().getElementNames());
            else data=extract(document,Boolean.parseBoolean(request.getAttribute("exportPdf")));
            data.put("version",1);
            Files.writeString(assets.resolve("native.json"),json(data));
        }finally{if(document!=null)document.dispose();qi(XDesktop.class,desktop).terminate();}
    }
}
