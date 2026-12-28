"""Run inside the offline image with synthetic inputs. No API keys required."""
import base64
import io
import os
import subprocess
import wave
import tempfile
from process import create, read, Image, silk_voice
import pysilk as silk
import imageio_ffmpeg

assert os.getuid() == 65534

assert len(open('/proc/net/route').read().splitlines()) == 1
assert not os.path.exists('/var/run/docker.sock')
assert not os.access('/opt/process.py',os.W_OK)
assert not os.path.exists('/Users')
for kind in ('docx','pptx','xlsx'):
    result = create(kind, [['Hello','World'],['Next','=1+1']])
    output = read(base64.b64decode(result['file']),kind,0)
    assert 'World' in output['text'], output
    print(kind,output)
cover=io.BytesIO()
Image.new('RGB',(128,128),'blue').save(cover,format='JPEG')
slides=create('pptx',[['Update','Value']],cover.getvalue())
assert read(base64.b64decode(slides['file']),'pptx',1)['total']==2
pdf=io.BytesIO()
Image.new('RGB',(100,100),'blue').save(pdf,format='PDF')
assert read(pdf.getvalue(),'pdf',0)['images']
audio=io.BytesIO()
with wave.open(audio,'wb') as w:
    w.setparams((1,2,16000,0,'NONE',''))
    w.writeframes(bytes(32000))
assert read(audio.getvalue(),'wav',0)['wav']
encoded=io.BytesIO()
silk.encode(io.BytesIO(bytes(32000)),encoded,16000,24000)
assert base64.b64decode(silk_voice(encoded.getvalue(),0,True)['wav']).startswith(b'RIFF')
assert read(encoded.getvalue(),'silk',0)['wav']
ffmpeg=imageio_ffmpeg.get_ffmpeg_exe()
voice=subprocess.check_output([ffmpeg,'-loglevel','error','-f','wav','-i','pipe:0','-c:a','libopus','-f','ogg','pipe:1'],
                              input=audio.getvalue())
assert read(voice,'ogg',0)['wav']
video=subprocess.check_output([ffmpeg,'-loglevel','error','-f','lavfi','-i','color=red:size=48x48:rate=2','-t','7',
    '-movflags','frag_keyframe+empty_moov','-f','mp4','pipe:1'])
result=read(video,'mp4',0)
assert result['frameSeconds']==[0,5],result['frameSeconds']
assert len(result['images'])==2
with tempfile.TemporaryDirectory() as folder:
    path = folder + '/video.mp4'
    subprocess.run([ffmpeg,'-loglevel','error','-f','lavfi','-i','testsrc2=size=320x240:rate=10','-t','10','-threads','1','-c:v','mpeg4',path],check=True)
    with open(path,'rb') as f:
        assert read(f.read(),'mp4',7)['frameSeconds']==[7]
print('PASS isolation, Office, PDF, WAV, Ogg Opus and sampled video')
