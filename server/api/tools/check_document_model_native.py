"""Opt-in real MinerU smoke using the shared production runtime."""
import argparse,json
from pathlib import Path
from PIL import Image,ImageDraw,ImageFont
from parsers import mineru_runtime

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--root',type=Path,required=True);args=parser.parse_args()
    args.root.mkdir(parents=True,exist_ok=True)
    image=Image.new('RGB',(640,180),'white')
    ImageDraw.Draw(image).text((30,45),'KNU 51038\n08:11 09:13',fill='black',font=ImageFont.load_default(size=32))
    result=mineru_runtime.extract(image)
    text=' '.join(b.get('content') or '' for b in result['blocks'])
    assert all(word in text for word in ['51038','08:11','09:13']),text
    assert not mineru_runtime.status()['loaded']
    (args.root/'result.json').write_text(json.dumps(result,ensure_ascii=False,indent=2))
    print('MinerU actual OCR and model release passed')

if __name__=='__main__':main()
