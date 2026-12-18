package app.grandvisor.a2.compose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Isolated synthetic matched control: no playback, network, account or app data. */
class DashboardActivity:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme=darkColorScheme()) { Dashboard() } }
    }
}

@Composable private fun Dashboard(){
    var feeds by remember{mutableIntStateOf(4)}
    var playing by remember{mutableStateOf(true)}
    var fontScale by remember{mutableFloatStateOf(1f)}
    var query by remember{mutableStateOf("")}
    val rows=remember{(1..20).map { n ->
        String.format(Locale.US,"%d  Driver %02d   +%d.%03d",n,n,n/3,(n*73)%1000)
    }}
    Column(Modifier.fillMaxSize().background(Color(0xff0c1424)).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("GrandVisor · synthetic UI",color=Color(0xffeeeeee),fontSize=(20*fontScale).sp,fontWeight=FontWeight.Bold)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            for(n in listOf(1,4,8))Button(onClick={feeds=n}){Text("$n feed${if(n==1)"" else "s"}")}
            Button(onClick={playing=!playing}){Text(if(playing)"Pause" else "Play")}
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
            OutlinedTextField(query,{query=it},Modifier.weight(1f),placeholder={Text("Synthetic driver search")},singleLine=true)
            Button(onClick={fontScale=1f}){Text("Text 100%")}
            Button(onClick={fontScale=2f}){Text("Text 200%")}
        }
        Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Column(Modifier.weight(3f).fillMaxHeight().background(Color(0xff17243a)),verticalArrangement=Arrangement.spacedBy(4.dp)){
                val columns=if(feeds==1)1 else 2
                repeat(feeds/columns){row->Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    repeat(columns){col->Box(Modifier.weight(1f).fillMaxHeight().background(Color(0xff263d5d)).border(1.dp,Color(0xff6983a5)),contentAlignment=Alignment.Center){
                        Text("Synthetic ${row*2+col+1}",color=Color(0xfff5f7fb),fontSize=(14*fontScale).sp)
                    }}
                }}
            }
            // Deliberately compose all 20 rows, matching the Slint ScrollView
            // workload rather than comparing it to a lazy virtualized list.
            Column(Modifier.weight(2f).fillMaxHeight().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(2.dp)){
                for(row in rows)Box(Modifier.fillMaxWidth().height((30*fontScale).dp).background(Color(0xff203047)).padding(start=6.dp),contentAlignment=Alignment.CenterStart){
                    Text(row,color=Color(0xffeeeeee),fontSize=(12*fontScale).sp)
                }
            }
        }
        Text("Synthetic only · no decoder or video surface",color=Color(0xffa8b6ce),fontSize=(12*fontScale).sp)
    }
}
