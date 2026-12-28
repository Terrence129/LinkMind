"""One bounded operation on stdin. No model-provided code, URLs or paths."""
import base64
import io
import json
import resource
import os
import re
import subprocess
import sys
import zipfile

resource.setrlimit(resource.RLIMIT_CPU, (16, 18))
resource.setrlimit(resource.RLIMIT_FSIZE, (32 << 20, 32 << 20))
if sys.platform == 'linux':
    resource.setrlimit(resource.RLIMIT_AS, (900 << 20, 900 << 20))
from PIL import Image, ImageOps

Image.MAX_IMAGE_PIXELS = 18000000


def encode(data):
    return base64.b64encode(data).decode('ascii')


def preview(image):
    if image.width * image.height > Image.MAX_IMAGE_PIXELS:
        raise ValueError()
    image.thumbnail((1440, 1440))
    image = ImageOps.exif_transpose(image)
    output = io.BytesIO()
    canvas = Image.new('RGB', image.size, 'white')
    canvas.paste(image.convert('RGBA'), mask=image.convert('RGBA').getchannel('A'))
    canvas.save(output, format='JPEG', quality=88)
    return 'data:image/jpeg;base64,' + encode(output.getvalue())


def office(data, kind, offset):
    from defusedxml.ElementTree import fromstring
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        files = archive.infolist()
        if len(files) > 1500 or sum(x.file_size for x in files) > 40000000 or any(
                x.file_size > 12000000 or x.file_size > 300 * x.compress_size or
                (x.filename.lower().endswith('.bin') and '/printerSettings/' not in x.filename) for x in files):
            raise ValueError()
        def xml(path):
            return fromstring(archive.read(path))
        if kind == 'xlsx':
            import openpyxl
            book = openpyxl.load_workbook(io.BytesIO(data), read_only=True, keep_links=False)
            lines = []
            for sheet in book:
                for i, row in enumerate(sheet.iter_rows(max_row=1001, max_col=40), 1):
                    values = [c.coordinate + '=' + str(c.value)[:300] for c in row if c.value is not None]
                    if values:
                        lines.append(sheet.title + ' ' + ' '.join(values))
                    if len(lines) >= 3000:
                        break
                if len(lines) >= 3000:
                    break
            return text_page(lines, offset, 'Cells A:AN, first 1001 rows/sheet, up to 3000 nonempty rows. Formulas not evaluated.')
        if kind == 'docx':
            root = xml('word/document.xml')
            return text_page([''.join(t.text or '' for t in p.findall('.//{*}t')) for p in root.findall('.//{*}p')],
                             offset, 'Main body paragraphs only')
        slides = xml('ppt/presentation.xml').find('{*}sldIdLst')
        rels = {e.get('Id'): e.get('Target') for e in xml('ppt/_rels/presentation.xml.rels')}
        rid = slides[offset].get('{http://schemas.openxmlformats.org/officeDocument/2006/relationships}id')
        slide = xml('ppt/' + rels[rid])
        return dict(slide=offset+1, total=len(slides), text=' '.join(t.text or '' for t in slide.findall('.//{*}t'))[:8000],
                    coverage='Slide text only')


def text_page(lines, offset, coverage):
    return dict(text='\n'.join(lines[offset:offset+80])[:8000], first=offset+1, total=len(lines), coverage=coverage)


def wav(pcm):
    import wave
    buf = io.BytesIO()
    with wave.open(buf, 'wb') as w:
        w.setparams((1, 2, 16000, 0, 'NONE', ''))
        w.writeframes(pcm)
    return encode(buf.getvalue())


def silk_voice(data, offset, preview=False):
    import pysilk as silk
    if len(data) > 2 << 20 or not data.startswith((b'#!SILK_V3', b'\x02#!SILK_V3')):
        raise ValueError()
    pcm = io.BytesIO()
    silk.decode(io.BytesIO(data), pcm, 16000)
    if not 0 <= offset * 32000 < pcm.tell() <= 120 * 32000:
        raise ValueError()
    pcm.seek(offset * 32000)
    return dict(wav=wav(pcm.read(-1 if preview else 30 * 32000)), startSeconds=offset,
                coverage='Voice recording' if preview else 'Up to 30 seconds of audio')


def recording(data, kind, offset):
    import imageio_ffmpeg
    # A seekable private copy handles phone videos with the index at the end.
    from tempfile import NamedTemporaryFile
    with NamedTemporaryFile(dir='/tmp') as source:
        source.write(data)
        source.flush()
        return sample(imageio_ffmpeg.get_ffmpeg_exe(), source.name, kind, offset)


def sample(ffmpeg, path, kind, offset):
    fmt = {'mp4':'mov', 'mov':'mov', 'webm':'matroska', 'wav':'wav', 'mp3':'mp3', 'm4a':'mov', 'ogg':'ogg'}[kind]
    cmd = [ffmpeg, '-nostdin', '-loglevel', 'error', '-protocol_whitelist', 'file,pipe',
           '-max_alloc', '67108864', '-threads', '1', '-f', fmt, '-ss', str(offset), '-i', path]
    def run(args):
        return subprocess.run(cmd + args + ['pipe:1'], stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=9).stdout
    result = dict(startSeconds=offset, coverage='Up to 30 seconds of audio')
    if kind in ('mp4', 'mov', 'webm'):
        result['images'] = []
        result['frameSeconds'] = []
        for second in (offset, offset+5, offset+10):
            cmd[-3] = str(second)
            frame = run(['-frames:v','1','-vf','scale=1280:1280:force_original_aspect_ratio=decrease',
                         '-f','image2pipe','-vcodec','mjpeg'])
            if not frame:
                break
            result['images'].append(preview(Image.open(io.BytesIO(frame))))
            result['frameSeconds'].append(second)
        cmd[-3] = str(offset)
    pcm = run(['-vn','-t','30','-ar','16000','-ac','1','-f','s16le'])
    if pcm:
        result['wav'] = wav(pcm)
    if not pcm and not result.get('images'):
        raise ValueError()
    return result


def read(data, kind, offset):
    if kind in ('png','jpg','jpeg','gif','webp'):
        image = Image.open(io.BytesIO(data), formats=['PNG','JPEG','GIF','WEBP'])
        return dict(images=[preview(image)], coverage='First frame')
    if kind == 'pdf':
        import pypdfium2
        pdf = pypdfium2.PdfDocument(data)
        page = pdf[offset]
        scale = min(2, 1440/max(page.get_size()))
        return dict(page=offset+1, total=len(pdf), text=page.get_textpage().get_text_bounded()[:8000],
                    images=[preview(page.render(scale=scale).to_pil())])
    if kind in ('xlsx','docx','pptx'):
        return office(data, kind, offset)
    if kind == 'silk':
        return silk_voice(data, offset)
    return recording(data, kind, offset)


def create(kind, rows, cover=None):
    if not 1 <= len(rows) <= 500 or any(not 1 <= len(row) <= 40 for row in rows):
        raise ValueError()
    buf = io.BytesIO()
    if kind == 'docx':
        from docx import Document
        doc = Document()
        if cover:
            from docx.shared import Inches
            doc.add_picture(io.BytesIO(cover), width=Inches(5))
        for row in rows:
            doc.add_heading(row[0], level=1)
            for para in row[1:]:
                doc.add_paragraph(para)
        doc.save(buf)
        Document(io.BytesIO(buf.getvalue()))
    elif kind == 'pptx':
        from pptx import Presentation
        doc = Presentation()
        if cover:
            img = Image.open(io.BytesIO(cover))
            scale = min(doc.slide_width/img.width, doc.slide_height/img.height)
            w, h = int(img.width*scale), int(img.height*scale)
            slide = doc.slides.add_slide(doc.slide_layouts[6])
            slide.shapes.add_picture(io.BytesIO(cover), (doc.slide_width-w)//2, (doc.slide_height-h)//2, w, h)
        for row in rows:
            if len(row[0]) > 55 or sum(map(len,row[1:])) > 360:
                raise ValueError()
            slide = doc.slides.add_slide(doc.slide_layouts[1])
            slide.shapes.title.text = row[0]
            slide.placeholders[1].text = '\n'.join(row[1:])
        doc.save(buf)
        Presentation(io.BytesIO(buf.getvalue()))
    elif kind == 'xlsx':
        import openpyxl
        doc = openpyxl.Workbook()
        for i, row in enumerate(rows, 1):
            for j, value in enumerate(row, 1):
                cell = doc.active.cell(i, j, value)
                cell.data_type = 's'
                if re.fullmatch(r'-?(0|[1-9][0-9]{0,11})([.][0-9]{1,8})?', value):
                    cell.value = float(value)
                elif re.fullmatch(r'=SUM\([A-Z]{1,2}[1-9][0-9]{0,2}:[A-Z]{1,2}[1-9][0-9]{0,2}\)',value):
                    cell.data_type = 'f'
                doc.active.column_dimensions[cell.column_letter].width = 22
        doc.save(buf)
        openpyxl.load_workbook(io.BytesIO(buf.getvalue()))
    else:
        raise ValueError()
    return dict(file=encode(buf.getvalue()))


if __name__ == '__main__':
    if os.getuid()!=65534 or not os.path.isfile('/.dockerenv'):
        raise SystemExit('Run this worker only in the isolated media image')
    request = json.load(sys.stdin)
    if 'code' in request:
        # This branch is only launched inside an ephemeral, offline container.
        import contextlib
        captured = io.StringIO()
        with contextlib.redirect_stdout(captured):
            env = {'data': base64.b64decode(request.get('data', ''))}
            exec(request['code'], env)
        output = dict(text=captured.getvalue()[:10000])
        if isinstance(env.get('image'),Image.Image):
            buf = io.BytesIO()
            env['image'].save(buf,format='PNG')
            output['png'] = encode(buf.getvalue())
    elif 'silkPreview' in request:
        output = silk_voice(base64.b64decode(request['silkPreview']), 0, True)
    elif 'rows' in request:
        output = create(request['kind'], request['rows'], base64.b64decode(request.get('cover','')))
    else:
        output = read(base64.b64decode(request['data']), request['kind'], request['offset'])
    print(json.dumps(output, ensure_ascii=False))
