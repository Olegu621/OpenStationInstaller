from pathlib import Path
import tempfile,subprocess as sp,sys
def method(file,header):
 s=(Path('../app/src/main/java/dev/openstation/installer')/(file+'.java')).read_text(encoding="utf-8")
 a=s.index("    "+header)
 return s[a:s.index("\n    }",a)+6]
def test(code,main,label=None):
 with tempfile.TemporaryDirectory() as td:
  out=Path(td)
  names=[]
  for name,text in code.items():
   f=out/(name+'.java');f.write_bytes(text.encode());names.append(str(f))
  sp.run(['javac','-encoding','UTF-8','-d',td,*names],check=True)
  r=sp.run(['java','-cp',td,main],capture_output=True,timeout=10)
  log=(r.stderr+r.stdout).decode("utf8","replace")
  if label is None:
   assert r.returncode==0,log
   print(log.strip())
  else:
   assert r.returncode!=0 and 'AssertionError: '+label in log, log
   print('DETECTED',label,log.splitlines()[0])
obs=next(Path('installer-core/src/main').rglob("InstallObserver.java")).read_text('utf8')
ot=next(Path('installer-core/src/test').rglob("ObserverTest.java")).read_text('utf8')
main="dev.openstation.installer.core.ObserverTest"
def mutate(src,a,b):
 assert src.count(a)==1,a
 return src.replace(a,b)
test({'InstallObserver':obs,'ObserverTest':ot},main)
for label,a,b in [
 ("rc1","source.tail(phase,40)","source.tail(phase,16)"),
 ("disconnects","lost++;","lost+=2;"),
 ("timeout","FIRST_MS = 1200000","FIRST_MS = 1197000"),
 ("sequence","!initialBoot.equals(s.bootId)","true"),
 ("marker","if(!s.marker)","if(false)"),
 ("tailIO",'tail="log unavailable";','return new Report(Phase.DONE,phase,"wrong",lost);')
]:
 test({'InstallObserver':mutate(obs,a,b),'ObserverTest':ot},main,label)
ap=method("SetupOrchestrator","static boolean apReadbackMatches(")
pw=method("SetupOrchestrator","static boolean plausiblePassphrase(")
gv=method("InstallerEngine","static String grepValue(")
cases=method("DeviceSelfTestActivity","private void testReviewValues(")
harness="""class SetupOrchestrator {
%s
%s
}
class InstallerEngine {
%s
}
public class LocalChecks {
void check(String label, boolean ok,String ignored){
 if(!ok)throw new AssertionError(label);
 System.out.println("PASS "+label);
}
%s
public static void main(String[] args){new LocalChecks().testReviewValues();}
}"""%(ap,pw,gv,cases)
test({'LocalChecks':harness},'LocalChecks')
for label,a,b in [
 ('SSID equal','requestedSsid.equals(storedSsid)','false'),
 ('SSID other','requestedSsid.equals(storedSsid)','storedSsid!=null'),
 ('SSID null','requestedSsid != null &&','requestedSsid == null ||'),
 ('length 9','actual.length() >= 8','actual.length() >= 10'),
 ('length 7','actual.length() >= 8','actual.length() >= 7'),
 ('masked',"actual.indexOf('*') < 0",'true'),
 ('grepValue','text.indexOf(prefix)','-1')
]:
 test({'LocalChecks':mutate(harness,a,b)},'LocalChecks',label)
print("All baseline checks passed. Detected 13/13 mutations.")
