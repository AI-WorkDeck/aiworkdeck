# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compare saved master prototypes, artwork order and layout names without prompt exclusions."""
import posixpath
from zipfile import ZipFile
from xml.etree import ElementTree as E
P='{http://schemas.openxmlformats.org/presentationml/2006/main}';A='{http://schemas.openxmlformats.org/drawingml/2006/main}';R='{http://schemas.openxmlformats.org/officeDocument/2006/relationships}'
def read(path):
 with ZipFile(path)as z: parts={n:E.fromstring(z.read(n))for n in z.namelist()if n.endswith(('.xml','.rels'))}
 def rel(part):
  d,n=posixpath.split(part);return {x.get('Id'):posixpath.normpath(posixpath.join(d,x.get('Target'))).lstrip('/')for x in parts.get(d+'/_rels/'+n+'.rels',[])if x.get('TargetMode')!='External'}
 pres=parts['ppt/presentation.xml'];pr=rel('ppt/presentation.xml');masters=[]
 for ref in pres.findall('./'+P+'sldMasterIdLst/'+P+'sldMasterId'):
  name=pr[ref.get(R+'id')];root=parts[name];rels=rel(name);layouts=[]
  for x in root.findall('./'+P+'sldLayoutIdLst/'+P+'sldLayoutId'):
   part=rels[x.get(R+'id')];l=parts[part];layouts.append({'part':part,'name':l.find(P+'cSld').get('name',''),'type':l.get('type'),'root':l})
  masters.append({'part':name,'root':root,'layouts':layouts})
 return parts,masters,rel

def shape(root,role):
 for s in root.findall('.//'+P+'sp'):
  ph=s.find('.//'+P+'ph')
  if ph is not None and ph.get('type','obj')in(('title','ctrTitle')if role=='title'else('body','obj')):return s

def profile(s,master,role):
 inherited=shape(master,role);chain=[inherited,s]if inherited is not s else[s];bp={};geo={};pp={};children={}
 style=master.find('./'+P+'txStyles/'+P+('titleStyle'if role=='title'else'bodyStyle')+'/'+A+'lvl1pPr')
 nodes=[style]
 for item in chain:
  if item is None:continue
  n=item.find('./'+P+'txBody/'+A+'bodyPr')
  if n is not None:bp.update(n.attrib)
  n=item.find('./'+P+'spPr/'+A+'xfrm')
  if n is not None:
   geo.update(n.attrib)
   for x in n:geo[x.tag.removeprefix(A)]=x.attrib
  nodes += [item.find('./'+P+'txBody/'+A+'lstStyle/'+A+'lvl1pPr'),item.find('./'+P+'txBody/'+A+'p/'+A+'pPr')]
 for n in nodes:
  if n is not None:
   pp.update(n.attrib)
   for x in n:children[x.tag.removeprefix(A)]=x.attrib
 r=s.find('./'+P+'txBody/'+A+'p/'+A+'r/'+A+'rPr') if s is not None else None
 size=(r.get('sz')if r is not None else None)or children.get('defRPr',{}).get('sz')
 return {'direction':bp.get('vert','horz'),'positionSize':geo,'anchor':bp.get('anchor','t'),'alignment':pp.get('algn','l'),'fontSize':size,'bullets':{k:v for k,v in children.items()if k.startswith('bu')},'paragraphProperties':pp,'bodyProperties':bp}
