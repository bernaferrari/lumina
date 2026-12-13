"""Original 120 BPM cue. Run with Python and NumPy from project root."""
import numpy as np, wave
R=48000
out=np.zeros((24*R,2))
rng=np.random.default_rng(812)
def t(d):return np.arange(round(R*d))/R
def add(at,y,p=0):
    i=round(at*R)
    n=min(len(y),len(out)-i)
    if n<=0:return
    y=y[:n]*np.minimum(1,np.arange(n)[::-1]/650)
    out[i:i+n]+=y[:,None]*np.sqrt([1-p,1+p])
def hz(m):return 440*2**((m-69)/12)
def note(at,m,d,a,p=0,attack=.006,tail=.24):
    x=t(d); ph=6.283185*hz(m)*x
    y=(np.sin(ph+.65*np.exp(-25*x)*np.sin(2*ph))+.27*np.sin(ph*2.003)+.11*np.sin(ph*3.01))*(1-np.exp(-x/attack))*np.exp(-x/tail)*a
    add(at,y,p)
    if m>52:
        for i in range(1,4):add(at+.375*i,y*.26**i,(-1)**i*.62)
def noise(d):
    x=t(d);w=rng.normal(size=len(x))
    return x,np.diff(w,prepend=0)*.5
for bar,(root,chord) in enumerate([(33,[52,56,59,61]),(37,[56,59,63,64]),(35,[54,57,61,62]),(38,[54,57,61,64]),(33,[52,56,59,61]),(37,[52,56,59,63]),(35,[54,57,61,62]),(38,[54,57,61,64]),(40,[56,59,62,66]),(37,[52,56,59,63]),(33,[52,56,59,64]),(33,[52,56,59,61])]):
    s=2*bar
    for j,m in enumerate(chord):
        note(s+.017*j,m,2.55,.10,(j-1.5)*.39,.095,1.25)
    for k in ([0,.75,1.5] if bar<10 else [0]):
        note(s+k,root+(12 if k==.75 else 0),.69,.32,0,.012,.33)
    motif=[(0,1),(.375,2),(.75,3),(1.5,0)] if bar%2==0 else [(.25,3),(.75,2),(1.25,1)]
    if bar==10:motif=[(.5,0),(.75,1),(1,3)]
    if bar==11:motif=[]
    for k,j in motif:note(s+k,chord[j]+12,.98,.123,(j-1.5)*.2)
    if bar==11:break
    for k in ([0] if bar in [0,10] else [0,1,1.75] if bar%2 else [0,.75,1.25]):
        x=t(.43);add(s+k,.63*np.sin(6.283*(49*x+2.9*(1-np.exp(-39*x))))*np.exp(-10*x))
    if 0<bar<10:
        for k in [.5,1.5]:
            x,w=noise(.22)
            add(s+k,(.19*w+.14*np.sin(1160*x))*np.exp(-24*x))
        for k in range(16):
            if k%2==0 or (k%4==3 and bar<3):continue
            x,w=noise(.12);add(s+k/8,w*(.08 if k%4==1 else .042)*np.exp(-51*x),.4*(-1)**(k//2))
for b in [2,6,8.5,11,14,20]:
    x,w=noise(.8);w=np.convolve(w,np.hanning(22),mode='same')
    add(b-.62,.038*w*np.exp(-abs(x-.62)*6),.2)
out=np.tanh(out*1.48)*.92*np.clip((24-t(24))/.95,0,1)[:,None]
with wave.open('assets/pocket.wav','wb') as f:
    f.setparams((2,2,R,0,'NONE',''));f.writeframes((out*32767).astype('<i2').tobytes())
