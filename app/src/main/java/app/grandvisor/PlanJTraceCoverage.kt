package app.grandvisor

import java.io.File
import java.io.InputStream

/** Bounded streaming scan of uncompressed Perfetto Trace/TracePacket protobuf.
 * Checks producer payload and target PID, not symbols, stack quality or scanout.
 * The independent host trace-processor/heap validator remains authoritative. */
internal object PlanJTraceCoverage {
    data class Result(val valid:Boolean,val detail:String)
    private class Cursor(val input:InputStream,val cancelled:()->Boolean){
        var pos=0L
        fun read(end:Long):Int{
            check(pos<end){"Truncated protobuf"}
            val b=input.read();check(b>=0){"Unexpected EOF"};pos++;return b
        }
        fun varint(end:Long):Long{
            var value=0L
            for(i in 0..9){
                val b=read(end)
                if(i==9)check(b<=1){"Invalid protobuf varint"}
                value=value or ((b and 127).toLong() shl (i*7))
                if(b and 128==0)return value
            }
            error("Invalid protobuf varint")
        }
        fun skip(end:Long){
            check(end>=pos)
            while(pos<end){
                check(!cancelled()){"Trace scan cancelled"}
                val n=input.skip(end-pos)
                if(n==0L)read(end) else pos+=n
            }
        }
        // For wire 2 the value is an absolute nested end, for wire 0 a scalar.
        fun walk(end:Long,visit:(Int,Int,Long)->Unit){
            while(pos<end){
                check(!cancelled()){"Trace scan cancelled"}
                val tag=varint(end);val field=(tag ushr 3).toInt();val wire=(tag and 7).toInt()
                check(field>0&&tag ushr 3<=536870911L){"Invalid protobuf field"}
                when(wire){
                    0->visit(field,wire,varint(end))
                    2->{val len=varint(end);check(len in 0..(end-pos)){"Invalid protobuf length"}
                        val stop=pos+len;visit(field,wire,stop);check(pos<=stop);skip(stop)}
                    1,5->{val stop=pos+if(wire==1)8 else 4;check(stop<=end);skip(stop)}
                    else->error("Unsupported protobuf wire type $wire")
                }
            }
            check(pos==end)
        }
    }
    fun inspect(file:File,mode:String,pid:Int,cancelled:()->Boolean={false}):Result{
        val size=file.length()
        check(pid>0&&size in 1L..(1024L*1024*1024))
        return file.inputStream().buffered(64*1024).use{inspect(it,size,mode,pid,cancelled)}
    }
    internal fun inspect(input:InputStream,size:Long,mode:String,pid:Int,cancelled:()->Boolean={false}):Result{
        require(mode in setOf("NATIVE","JAVA","SYSTEM")&&pid>0&&size in 1L..(1024L*1024*1024))
        val c=Cursor(input,cancelled)
        var packets=0;var compressed=0;var nativeSamples=0L;var nativeErrors=0
        var javaObjects=0L;var javaRoots=0L;var javaTypes=0L;var sched=0L;var frames=0L
        val snapshots=HashSet<Long>()
        val nativeIndexes=HashMap<Long,Long>();val nativeContinued=HashMap<Long,Boolean>()
        data class Graph(var index:Long=-1,var objects:Long=0,var roots:Long=0,var types:Long=0)
        val javaGraphs=HashMap<Long,Graph>()
        var completeGraphs=0;var badGraphs=0
        var indexErrors=0
        c.walk(size){outer,wire,packetEnd->
            if(outer==1&&wire==2){
                packets++
                var seq=0L;var nativeIndex:Long?=null;var nativeMore=false
                var javaIndex:Long?=null;var javaMore=false;var javaTarget=false
                var packetObjects=0L;var packetRoots=0L;var packetTypes=0L
                c.walk(packetEnd){tag,w,value->
                    if(tag==10&&w==0)seq=value
                    if(tag==50&&w==2&&value>c.pos)compressed++
                    if(mode=="NATIVE"&&tag==37&&w==2){
                        nativeIndex=0L
                        c.walk(value){f,k,v->
                            if(f==7&&k==0)nativeIndex=v
                            if(f==6&&k==0)nativeMore=v!=0L
                            if(f==5&&k==2){
                                var target=0L;var time=0L;var count=0L;var faults=0
                                c.walk(v){a,b,x->
                                    if(a==1&&b==0)target=x
                                    if(a==9&&b==0)time=x
                                    if(a==2&&b==2&&x>c.pos)count++
                                    if(b==0&&(a==4||a==6||a==7||a==8||a==10||a==14)&&x!=0L)faults++
                                }
                                if(target==pid.toLong()){
                                    nativeSamples+=count;nativeErrors+=faults
                                    if(count>0&&time>0){check(snapshots.size<10000);snapshots.add(time)}
                                }
                            }
                        }
                    }
                    if(mode=="JAVA"&&tag==56&&w==2){
                        var target=0L;var objects=0L;var roots=0L;var types=0L;var index=0L;var more=false
                        c.walk(value){f,k,v->
                            if(f==1&&k==0)target=v
                            if(f==2&&k==2&&v>c.pos)objects++
                            if(f==7&&k==2&&v>c.pos)roots++
                            if(f==9&&k==2&&v>c.pos)types++
                            if(f==5&&k==0)more=v!=0L
                            if(f==6&&k==0)index=v
                        }
                        if(target==pid.toLong()){javaTarget=true;packetObjects=objects;packetRoots=roots;packetTypes=types;javaObjects+=objects;javaRoots+=roots;javaTypes+=types;javaIndex=index;javaMore=more}
                    }
                    if(mode=="SYSTEM"&&tag==1&&w==2){
                        c.walk(value){f,k,v->
                            if(f==2&&k==2){
                                c.walk(v){a,b,x->
                                    if(a==4&&b==2){
                                        var target=false
                                        c.walk(x){n,t,y->if(t==0&&(n==2||n==6)&&y==pid.toLong())target=true}
                                        if(target)sched++
                                    }
                                }
                            }
                            if(f==4&&k==2){
                                c.walk(v){a,b,x->
                                    if(a==3&&b==2)while(c.pos<x){if(c.varint(x)==pid.toLong())sched++}
                                    if(a==3&&b==0&&x==pid.toLong())sched++
                                }
                            }
                        }
                    }
                    if(mode=="SYSTEM"&&tag==76&&w==2){
                        c.walk(value){f,k,v->
                            if(f==4&&k==2){
                                var target=false
                                c.walk(v){a,b,x->if(a==4&&b==0&&x==pid.toLong())target=true}
                                if(target)frames++
                            }
                        }
                    }
                }
                nativeIndex?.let{index->
                    if(seq==0L||nativeIndexes.size>=4096)indexErrors++
                    else{
                        nativeIndexes.put(seq,index)?.let{if(index!=it+1)indexErrors++}
                        nativeContinued[seq]=nativeMore
                    }
                }
                if(javaTarget)javaIndex?.let{index->
                    if(seq==0L||javaGraphs.size>=4096)indexErrors++
                    else{
                        val g=javaGraphs.getOrPut(seq){Graph()}
                        if(index!=g.index+1)indexErrors++
                        g.index=index;g.objects+=packetObjects;g.roots+=packetRoots;g.types+=packetTypes
                        if(!javaMore){
                            if(g.objects>0&&g.roots>0&&g.types>0)completeGraphs++ else badGraphs++
                            javaGraphs.remove(seq)
                        }
                    }
                }
            }
        }
        val unfinished=nativeContinued.values.count{it}+javaGraphs.size
        val valid=packets>0&&compressed==0&&indexErrors==0&&unfinished==0&&when(mode){
            "NATIVE"->nativeSamples>0&&snapshots.size>=3&&nativeErrors==0
            "JAVA"->completeGraphs>0&&badGraphs==0
            else->sched>0&&frames>0
        }
        return Result(valid,"packets=$packets,compressed=$compressed,nativeSamples=$nativeSamples,snapshots=${snapshots.size},nativeErrors=$nativeErrors,javaObjects=$javaObjects,javaRoots=$javaRoots,javaTypes=$javaTypes,completeGraphs=$completeGraphs,badGraphs=$badGraphs,targetSched=$sched,targetFrames=$frames,indexErrors=$indexErrors,unfinished=$unfinished")
    }
}
