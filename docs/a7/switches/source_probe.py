"""Local-only source inspection for A7. Prints counts and timing, never URLs or payloads."""
from collections import Counter, defaultdict
from fractions import Fraction
import argparse
import json
from pathlib import Path
import re
import subprocess
import zipfile


def lines(path):
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            for entry in z.infolist():
                if entry.filename.endswith(('.txt', '.log')) and entry.file_size <= 128 << 20:
                    yield b''  # Never match lanes from different exports.
                    with z.open(entry) as src:
                        yield from src
    else:
        with path.open('rb') as src:
            yield from src


def lane_evidence(fields):
    """Match only explicit metadata. Do not interpolate IDR times from flag indexes."""
    if fields.get('timingComplete') != 'true' or not re.fullmatch(
            r'\d+(?:,\d+)*',fields.get('syncIndexes','')):
        return None
    try:
        scale=int(fields['scale'])
        marks=tuple(map(int,fields['syncIndexes'].split(',')))
        count=int(fields['samples'])
        if scale<=0 or not marks or sorted(set(marks))!=list(marks) or marks[-1]>=count:
            return None
        shape=(count,Fraction(int(fields['ticks']),scale),Fraction(int(fields['baseDts']),scale),marks)
        ticks=fields.get('syncDtsPtsTicks','')
        if re.fullmatch(r'-?\d+/-?\d+(?:,-?\d+/-?\d+)*',ticks):
            sample_times=tuple(Fraction(int(t),scale) for t in re.split('[,/]',ticks))
            if len(sample_times)==2*len(marks):
                return (shape,sample_times)
        return (shape,None)
    except (KeyError,ValueError):
        return None


def inventory(records):
    feeds = defaultdict(set)
    export=0
    boxes,declines,exact=Counter(),Counter(),Counter()
    groups=defaultdict(dict)
    opens, parts, intervals, syncs, init_shapes, causes = (Counter() for _ in range(6))
    mosaic, fragments, unknown, verified, tricks, shifted, schedules = 0, 0, 0, 0, 0, 0, 0
    for raw in records:
        if not raw:
            export+=1
            continue
        if len(raw) > 65536:
            continue
        line = raw.decode(errors='replace')
        fields = dict(re.findall(r'\b(\w+)=([^\s]+)', line))
        event = fields.get('event')
        if 'S37_PREFIX_GROUP_EXTENTS ' in line and fields.get('trial')=='production':
            exact['exact' if fields.get('feeds') and fields.get('feeds')==fields.get('exactExtents') else 'unknown']+=1
        if 'S37_PREFIX_DECLINE ' in line and fields.get('trial')=='production':
            stage=fields.get('stage')
            declines[stage if stage in ('MEMORY_ADMISSION','LOCAL_UNIT_WAITING_FOR_SOURCE_SUFFIX') else 'other']+=1
        if 'PICKER_WARM epoch=' in line and fields.get('result') == 'SCHEDULED':
            schedules += 1
            if fields.get('press') == 'false':
                shifted += 1
        if 'A6_RECOVERY ' in line and fields.get('reason') in ('CAPACITY','PRESENTATION','STABLE'):
            causes[fields['reason']] += 1
        if 'S37_CMAF_RAP_CANDIDATES ' in line and fields.get('sampleCapped')=='false':
            count=fields.get('alignedIdrCandidates','')
            verified += int(count.isdigit() and int(count)>0)
        if 'HEVC_ARCHIVE_V1 ' not in line:
            continue
        if event == 'HLS_MASTER':
            for offer in fields.get('formats','').split('|'):
                item = offer.split('/')
                if len(item)!=10 or not re.fullmatch(r'\d+x\d+',item[0]):
                    continue
                if item[7].isdigit() and int(item[7]) & 16384:
                    tricks += 1
                elif item[4].startswith(('hvc1','hev1')) and item[9]=='false' and 'feed' in fields:
                    feeds[item[0]].add(fields['feed'])
        elif event=='HLS_INIT' and fields.get('entry') in ('hvc1','hev1') and fields.get('protected')=='false':
            size = fields.get('size','')
            if re.fullmatch(r'\d+x\d+',size):
                opens[size]+=1
                shape = re.search(r'tilesEnabled=(true|false)',line)
                if shape:
                    init_shapes[size+':tiles='+shape[1]]+=1
        elif event=='HLS_MEDIA' and fields.get('protected')=='false':
            size = fields.get('format','').split('/')[0]
            if re.fullmatch(r'\d+x\d+',size) and fields.get('parts','').isdigit():
                parts[size]+=int(fields['parts'])
        elif event=='SOURCE_FRAGMENT' and fields.get('protected')=='false':
            fragments+=1
            order=fields.get('boxes','')
            boxes[order if order in ('moof,mdat','moof,mdat,styp,sidx','styp,sidx,moof,mdat') else 'other']+=1
            keys=('atlas','epoch','group')
            lane=None
            if fields.get('lane','').isdigit() and all(fields.get(k,'') not in ('','null','-') for k in keys):
                lane=int(fields['lane'])
                pending=groups[(export,*(fields[k] for k in keys))]
                duplicate=lane in pending
                pending[lane]=None
            # Do not assign a resolution to a fragment based on an unrelated last init.
            if fields.get('syncCapped')=='true' or fields.get('syncFlagsUnknown','0')!='0':
                unknown+=1
                continue
            indexes = fields.get('syncIndexes','')
            if re.fullmatch(r'\d+(?:,\d+)*',indexes):
                syncs[indexes]+=1
            if lane is not None and not duplicate:
                pending[lane]=lane_evidence(fields)
            gaps = fields.get('syncDtsPtsGapsUs','')
            if re.fullmatch(r'\d+/\d+(?:,\d+/\d+)*',gaps):
                intervals.update(gaps.split(','))
            else:
                unknown+=1
        elif event=='CONTENT_PLAY_SCHEMA' and re.search(r'\b(mosaic|multiviewpreview|thumbnailgrid)\b',line,re.I):
            mosaic+=1
    pairs=Counter()
    for group in groups.values():
        if 0 not in group or len(group)<2:
            continue
        for slot,other in group.items():
            if not slot:
                continue
            main=group[0]
            if not other or not main:
                pairs['ambiguous']+=1
            elif main[0]!=other[0]:
                pairs['differentShapeOrStart']+=1
            elif main[1] is None or other[1] is None:
                pairs['sameIndexesAndStartOnly']+=1
            else:
                pairs['matchingSyncTicks' if main[1]==other[1] else 'differentSyncTicks']+=1
    return dict(advertisedHevcFeedCounts={k:len(v) for k,v in feeds.items()},laneZeroPairs=pairs,
                openedHevc=opens, initShapeEvidence=init_shapes, partialSegments=parts,
                trickPlayOffersExcluded=tricks, possibleMosaicSchemaHints=mosaic,
                fragmentBoxOrders=boxes,prefixDeclines=declines,groupExtentReports=exact,
                fragmentRecords=fragments, syncIndexCounts=syncs,
                syncGapCountsDtsPtsUs=intervals, missingExactTiming=unknown,
                alignedIdrCandidateReports=verified, warmSchedules=schedules,
                nonPressSchedules=shifted, recoveryReasons=causes)


def inspect_mp4(path):
    # One local, self-contained, clear MP4. Disallow network protocols, external tracks
    # or playlist resolution. Missing evidence never grants composition eligibility.
    if path.stat().st_size > 32 << 20:
        raise ValueError('oversize')
    data=path.read_bytes()
    if any(box in data for box in (b'encv', b'enca', b'tenc', b'senc', b'pssh')):
        raise ValueError('protected or ambiguous')
    def run(command):
        result=subprocess.run(command, input=data, capture_output=True,timeout=30)
        if result.returncode:
            raise ValueError('unreadable media')
        return result
    source=['-protocol_whitelist','cache,pipe','-read_ahead_limit','-1','-f','mov','-i','cache:pipe:0']
    info=json.loads(run(['ffprobe','-v','error',*source,'-select_streams','v',
        '-show_entries','stream=codec_name,width,height,time_base,avg_frame_rate','-of','json']).stdout)
    video,=info['streams']
    if video['codec_name']!='hevc':
        raise ValueError('not HEVC')
    tb=Fraction(video['time_base'])*1000000
    trace=run(['ffmpeg','-v','info',*source,'-map','0:v:0','-c:v','copy','-bsf:v',
               'trace_headers','-f','null','-']).stderr.decode(errors='replace')
    params={}
    pictures=[]
    names=('general_profile_idc','chroma_format_idc','bit_depth_luma_minus8',
           'bit_depth_chroma_minus8','log2_min_luma_coding_block_size_minus3',
           'log2_diff_max_min_luma_coding_block_size','tiles_enabled_flag',
           'num_tile_columns_minus1','num_tile_rows_minus1','uniform_spacing_flag',
           'loop_filter_across_tiles_enabled_flag')
    for line in trace.splitlines():
        match=re.search(r'Packet: .*?pts (-?\d+), dts (-?\d+)',line)
        if match:
            pictures.append((int(match[1]),int(match[2]),set()))
        value=re.search(r'\]\s+\d+\s+(\w+)\s+[01]+ = (\d+)$',line)
        if value:
            name,n=value[1],int(value[2])
            if name=='nal_unit_type' and n<32 and pictures:
                pictures[-1][2].add(n)
            if name in names and params.setdefault(name,n)!=n:
                raise ValueError('configuration changes')
    if not pictures or any(not types for _,_,types in pictures):
        raise ValueError('missing picture timing')
    entries=[(int(pts*tb),int(dts*tb)) for pts,dts,types in pictures if types<={19,20}]
    gaps=[(p-a,d-b) for (a,b),(p,d) in zip(entries,entries[1:])]
    return dict(width=video['width'],height=video['height'],rate=video['avg_frame_rate'],
                samples=len(pictures),headers=params,idrPtsDtsUs=entries,idrGapsUs=gaps,
                otherRandomAccessCandidates=sum(bool(types & {16,17,18,21}) for _,_,types in pictures),
                composition='requires synchronized source and native composition proof')


def playlist(text):
    """Read only public tag semantics, never follow or print a URI."""
    tags=[s.strip() for s in text.splitlines() if s.startswith('#EXT')]
    if not tags or tags[0]!='#EXTM3U':
        raise ValueError('playlist required')
    parts=[s for s in tags if s.startswith('#EXT-X-PART:')]
    return dict(parts=len(parts),independentParts=sum(bool(re.search(r'[:,]INDEPENDENT=YES(?:,|$)',s)) for s in parts),
        gaps=sum('GAP=YES' in s for s in parts),preloadHints=sum(s.startswith('#EXT-X-PRELOAD-HINT:') for s in tags),
        trickPlay=sum(s.startswith(('#EXT-X-I-FRAME-STREAM-INF:','#EXT-X-I-FRAMES-ONLY')) for s in tags),
        mosaicHints=sum(bool(re.search(r'\b(?:mosaic|thumbnail.grid|preview.grid)\b',s.split('URI=')[0],re.I)) for s in tags),
        keySignalled=any(s.startswith(('#EXT-X-KEY:','#EXT-X-SESSION-KEY:')) for s in tags))


if __name__=='__main__':
    cli=argparse.ArgumentParser()
    cli.add_argument('sources',type=Path,nargs='+')
    for source in cli.parse_args().sources:
        if source.suffix=='.mp4':
            result=inspect_mp4(source)
        elif source.suffix=='.m3u8':
            result=playlist(source.read_text())
        else:
            result=inventory(lines(source))
        print(json.dumps(result,sort_keys=True,indent=2))
