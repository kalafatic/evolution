import java.io.*;import java.nio.*;import java.nio.file.*;
public class CompareWeights {
 public static void main(String[] a) throws Exception {
  byte[] ba=Files.readAllBytes(Path.of(a[0])), bb=Files.readAllBytes(Path.of(a[1]));
  FloatBuffer fa=ByteBuffer.wrap(ba).asFloatBuffer(), fb=ByteBuffer.wrap(bb).asFloatBuffer();
  int n=Math.min(fa.remaining(), fb.remaining()); double max=0,sum=0,sum2=0,rmax=0;
  for(int i=0;i<n;i++){double d=fa.get(i)-fb.get(i); max=Math.max(max,Math.abs(d)); sum+=Math.abs(d); sum2+=d*d; if(Math.abs(fb.get(i))>1e-6) rmax=Math.max(rmax,Math.abs(d/fb.get(i)));}
  System.out.printf("n=%d maxAbsDiff=%.9g meanAbsDiff=%.9g relL2=%.9g maxRel=%.9g%n", n, max, sum/n, Math.sqrt(sum2)/(Math.sqrt(n)+1e-30), rmax);
 }
}
