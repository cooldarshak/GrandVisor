//! Identity fence for the process-wide single native engine. Hold admission
//! closed while the detached worker joins, without retaining the registry lock.
#[derive(Default)]
pub(crate) struct RetirementFence(Option<i64>);
impl RetirementFence {
    pub(crate) fn retiring(&self)->bool{self.0.is_some()}
    pub(crate) fn begin(&mut self,id:i64)->bool{
        if id<=0||self.retiring(){return false;}
        self.0=Some(id);true
    }
    pub(crate) fn finish(&mut self,id:i64)->bool{
        if self.0!=Some(id){return false;}
        self.0=None;true
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc,Mutex,mpsc};
    use std::thread;
    #[test]
    fn detached_join_never_pins_registry_or_admits_second_owner(){
        let registry=Arc::new(Mutex::new(RetirementFence::default()));
        let r=Arc::clone(&registry);
        let (entered_tx,entered_rx)=mpsc::channel();
        let (release_tx,release_rx)=mpsc::channel();
        let worker=thread::spawn(move||{
            assert!(r.lock().unwrap().begin(17));
            entered_tx.send(()).unwrap();
            release_rx.recv().unwrap(); // actual worker join analogue
            assert!(r.lock().unwrap().finish(17));
        });
        entered_rx.recv().unwrap();
        {
            // Critical property: lock can be acquired while join is held.
            let mut state=registry.try_lock().expect("registry blocked during retirement");
            assert!(state.retiring());
            assert!(!state.begin(18));
            assert!(!state.finish(18));
            assert!(state.retiring());
        }
        release_tx.send(()).unwrap();worker.join().unwrap();
        let mut state=registry.lock().unwrap();
        assert!(!state.retiring());
        assert!(state.begin(18));
        assert!(!state.finish(17));
        assert!(state.finish(18));
    }
}
