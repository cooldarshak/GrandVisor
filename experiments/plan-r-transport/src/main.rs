//! R-10O/P/Q: exact-payload TLS transport experiment on a credential-free
//! local fixture. No F1 URL, token, media, JNI or production dependency.
use reqwest::{Client, Version, StatusCode, Certificate, Url};
use reqwest::header::{ACCEPT_ENCODING, CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_RANGE, ETAG, IF_MATCH, RANGE};
use sha2::{Digest, Sha256};
use std::{error::Error, io, time::{Duration, Instant}};
use tokio::task::JoinSet;

type Result<T> = std::result::Result<T, Box<dyn Error + Send + Sync>>;
const SIZE: usize = 4 * 1024 * 1024;

fn require(ok: bool, message: &'static str) -> Result<()> {
    if ok { Ok(()) } else { Err(io::Error::other(message).into()) }
}
fn digest() -> String {
    let pattern: Vec<u8> = (0..251).map(|x|x as u8).collect();
    let mut hash = Sha256::new();
    for _ in 0..SIZE/251 { hash.update(&pattern); }
    hash.update(&pattern[..SIZE%251]);
    format!("{:x}",hash.finalize())
}
fn client(protocol: Version, cert: &Certificate) -> Result<Client> {
    let builder=Client::builder().https_only(true).no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .tls_certs_only([cert.clone()])
        .connect_timeout(Duration::from_secs(5)).timeout(Duration::from_secs(15))
        .pool_max_idle_per_host(4);
    let builder=match protocol {
        Version::HTTP_11=>builder.http1_only(),
        Version::HTTP_2=>builder.http2_prior_knowledge(),
        Version::HTTP_3=>builder.http3_prior_knowledge(),
        _=>return Err(io::Error::other("unknown protocol").into())
    };
    Ok(builder.build()?)
}
fn protocol_name(protocol:Version)->&'static str {
    match protocol {Version::HTTP_11=>"1.1",Version::HTTP_2=>"2",Version::HTTP_3=>"3",_=>"unknown"}
}
struct Part { data: Vec<u8>, first_ms: u128 }
async fn fetch(client:Client,url:Url,protocol:Version,etag:String,
               start:usize,end:usize,ranged:bool)->Result<Part>{
    let expected=end-start+1;
    let now=Instant::now();
    let mut request=client.get(url).version(protocol).header(ACCEPT_ENCODING,"identity");
    if ranged {
        request=request.header(RANGE,format!("bytes={start}-{end}")).header(IF_MATCH,etag.as_str());
    }
    let mut response=request.send().await?;
    if response.version()!=protocol {
        return Err(io::Error::other(format!("requested {:?}, actual {:?}",protocol,response.version())).into());
    }
    require(response.headers().get("x-pitwall-fixture-http").and_then(|h|h.to_str().ok())
        ==Some(protocol_name(protocol)),"server-observed protocol differs")?;
    require(response.status()==if ranged{StatusCode::PARTIAL_CONTENT}else{StatusCode::OK},
        "unexpected HTTP status")?;
    require(response.headers().get(ETAG).and_then(|h|h.to_str().ok())==Some(etag.as_str()),
        "fixture entity changed")?;
    require(response.headers().get(CONTENT_LENGTH).and_then(|h|h.to_str().ok())
        .and_then(|v|v.parse::<usize>().ok())==Some(expected),"wrong declared size")?;
    require(response.headers().get(CONTENT_ENCODING).map(|h|h=="identity").unwrap_or(true),
        "encoded range is invalid")?;
    if ranged {
        let range=format!("bytes {start}-{end}/{SIZE}");
        require(response.headers().get(CONTENT_RANGE).and_then(|h|h.to_str().ok())==Some(range.as_str()),
            "wrong Content-Range")?;
    }
    let mut data=Vec::with_capacity(expected);
    let mut first=None;
    while let Some(chunk)=response.chunk().await? {
        if chunk.is_empty(){continue;}
        if first.is_none(){first=Some(now.elapsed().as_millis());}
        require(chunk.len()<=expected-data.len(),"oversized response")?;
        data.extend_from_slice(&chunk);
    }
    require(data.len()==expected,"truncated response")?;
    Ok(Part{data,first_ms:first.ok_or_else(||io::Error::other("empty body"))?})
}
async fn trial(client:&Client,url:&Url,protocol:Version,parts:usize,sha:&str)->Result<(u128,u128)>{
    let mut tasks=JoinSet::new();
    let etag=format!("\"{sha}\"");
    for i in 0..parts {
        let start=SIZE*i/parts;
        let end=SIZE*(i+1)/parts-1;
        let c=client.clone(); let u=url.clone();let e=etag.clone();
        tasks.spawn(async move{Ok::<_,Box<dyn Error+Send+Sync>>((i,fetch(c,u,protocol,e,start,end,parts>1).await?))});
    }
    let mut result:Vec<Option<Part>>=(0..parts).map(|_|None).collect();
    while let Some(item)=tasks.join_next().await{
        let (i,part)=item??;
        require(result[i].is_none(),"duplicate range")?;
        result[i]=Some(part);
    }
    let mut hash=Sha256::new();let mut min=u128::MAX;let mut max=0;
    for entry in result{
        let part=entry.ok_or_else(||io::Error::other("missing range"))?;
        min=min.min(part.first_ms);max=max.max(part.first_ms);
        hash.update(part.data);
    }
    require(format!("{:x}",hash.finalize())==sha,"assembled digest mismatch")?;
    Ok((min,max))
}
#[tokio::main(flavor="multi_thread",worker_threads=4)]
async fn main()->Result<()> {
    let args:Vec<String>=std::env::args().collect();
    require(args.len()==4,"usage: transport <loopback https base> <ca.pem> <samples>")?;
    let base=Url::parse(&args[1])?;
    require(base.scheme()=="https"&&matches!(base.host_str(),Some("127.0.0.1")|Some("localhost"))
        &&base.username().is_empty()&&base.password().is_none()&&base.query().is_none()
        &&base.fragment().is_none(),"only a credential-free loopback TLS fixture is permitted")?;
    let ca=Certificate::from_pem(&std::fs::read(&args[2])?)?;
    let samples:usize=args[3].parse()?;
    require((1..=30).contains(&samples),"sample count outside 1..30")?;
    let sha=digest();
    for condition in ["shared","per-stream"] {
        let url=base.join(&format!("/fixture/{condition}"))?;
        for protocol in [Version::HTTP_11,Version::HTTP_2,Version::HTTP_3] {
            let warm=client(protocol,&ca)?;
            // Explicit successful warmup, not counted in comparisons.
            trial(&warm,&url,protocol,1,&sha).await?;
            // Rotate ordering to reduce systematic temperature/connection bias.
            for i in 0..samples {
                let orders=[[1,2,4],[2,4,1],[4,1,2]];
                for parts in orders[i%3] {
                    for mode in if i%2==0{["cold","warm"]}else{["warm","cold"]}{
                        let now=Instant::now();
                        let owned;
                        let c=if mode=="cold"{owned=client(protocol,&ca)?;&owned}else{&warm};
                        let (first,last)=trial(c,&url,protocol,parts,&sha).await?;
                        println!("{{\"engine\":\"rust-reqwest\",\"protocol\":\"{}\",\"condition\":\"{}\",\"mode\":\"{}\",\"ranges\":{},\"trial\":{},\"wallMs\":{},\"firstByteMinMs\":{},\"firstByteMaxMs\":{},\"bytes\":{},\"sha256\":\"{}\"}}",
                            protocol_name(protocol),condition,mode,parts,i,now.elapsed().as_millis(),first,last,SIZE,sha);
                    }
                }
            }
        }
    }
    Ok(())
}
