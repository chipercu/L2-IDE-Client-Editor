package dev.chipercu.l2;

import org.joml.Vector3f;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Arrays;

/** Orthographic software rasterizer. All mutable buffers belong to one background render worker. */
final class MeshRenderer {
    private final PreviewGlb model;
    private final AssetCatalog.Preview scene;
    private final Vector3f center = new Vector3f();
    private final float radius;
    private final float[] projected;
    private float[] depth = new float[0];
    private int[] pixels;
    private int width, height;
    private float scale, sinX, sinY, cosX, cosY;

    MeshRenderer(AssetCatalog.Preview scene, PreviewGlb.Clip clip) {
        this.scene = scene;
        model = scene.mesh();
        projected = new float[model.vertices.length];
        var initial = model.pose(clip, 0);
        Vector3f min = new Vector3f(Float.MAX_VALUE), max = new Vector3f(-Float.MAX_VALUE);
        float[] v = initial.positions();
        for (int i = 0; i < v.length; i += 3) {
            var p = new Vector3f(v[i], v[i+1], v[i+2]);
            min.min(p);
            max.max(p);
        }
        if (clip != null || v.length == 0) for (Vector3f p : initial.bones()) {
            min.min(p);
            max.max(p);
        }
        center.set(min).add(max).mul(.5f);
        float extent = 0;
        for (int i = 0; i < v.length; i += 3)
            extent = Math.max(extent, center.distance(v[i], v[i+1], v[i+2]));
        if (clip != null || v.length == 0) for (Vector3f p : initial.bones()) extent = Math.max(extent, center.distance(p));
        radius = Math.max(.0001f, extent);
    }

    BufferedImage render(int w, int h, float yaw, float pitch, float zoom, boolean wire, boolean skeleton,
                         PreviewGlb.Clip clip, float time) {
        width = w;
        height = h;
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        pixels = ((DataBufferInt)image.getRaster().getDataBuffer()).getData();
        if (depth.length != pixels.length) depth = new float[pixels.length];
        Arrays.fill(depth, -Float.MAX_VALUE);
        scale = Math.min(w,h) * .46f * zoom / radius;
        sinX = (float)Math.sin(pitch);
        cosX = (float)Math.cos(pitch);
        sinY = (float)Math.sin(yaw);
        cosY = (float)Math.cos(yaw);
        var pose = model.pose(clip, time);
        var v = pose.positions();
        for (int i = 0; i < v.length; i += 3) project(v[i], v[i+1], v[i+2], projected, i);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(125, 214, 240, 162));
        for (var part : model.sections) {
            var texture = scene.surfaces().get(part.slot());
            int[] ix = part.indices();
            for (int i = 0; i < ix.length; i += 3) {
                int a = ix[i], b = ix[i+1], c = ix[i+2];
                if (wire) {
                    line(g, projected, a, b);
                    line(g, projected, b, c);
                    line(g, projected, c, a);
                } else triangle(a, b, c, texture);
            }
        }
        if (skeleton || v.length == 0) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setStroke(new BasicStroke(2));
            var bones = pose.bones();
            float[] xy = new float[bones.length*3];
            for (int i = 0; i < bones.length; i++) {
                var p = bones[i];
                project(p.x, p.y, p.z, xy, i*3);
                g.setColor(new Color(0x63e5de));
                if (model.parents[i] >= 0) line(g, xy, model.parents[i], i);
                g.setColor(new Color(0xffc666));
                g.fillOval((int)xy[i*3]-3, (int)xy[i*3+1]-3, 6, 6);
            }
        }
        g.dispose();
        return image;
    }

    private void project(float px, float py, float pz, float[] out, int i) {
        float x = px-center.x, y = py-center.y, z = pz-center.z;
        float rz = z*cosY - x*sinY;
        out[i] = width*.5f + scale*(x*cosY + z*sinY);
        out[i+1] = height*.5f - scale*(y*cosX - rz*sinX);
        out[i+2] = scale*(y*sinX + rz*cosX);
    }

    private static void line(Graphics2D g, float[] p, int a, int b) {
        g.drawLine((int)p[3*a], (int)p[3*a+1], (int)p[3*b], (int)p[3*b+1]);
    }

    private void triangle(int a, int b, int c, BufferedImage tex) {
        float[] p = projected, uv = model.uv;
        float x = p[3*a], y = p[3*a+1], z = p[3*a+2];
        float bx = p[3*b]-x, by = p[3*b+1]-y, bz = p[3*b+2]-z;
        float cx = p[3*c]-x, cy = p[3*c+1]-y, cz = p[3*c+2]-z;
        float area = bx*cy-by*cx;
        if (Math.abs(area) < .001f) return;
        float nx = by*cz-bz*cy, ny = bz*cx-bx*cz;
        double dot = Math.abs((-.36*nx-.55*ny+.75*area)/Math.sqrt(nx*nx+ny*ny+area*area));
        float light = (float)Math.min(1, .37 + .68*dot);
        int left = Math.max(0, (int)(x+Math.min(0,Math.min(bx,cx))));
        int right = Math.min(width-1, (int)(x+Math.max(0,Math.max(bx,cx))));
        int top = Math.max(0, (int)(y+Math.min(0,Math.min(by,cy))));
        int bottom = Math.min(height-1, (int)(y+Math.max(0,Math.max(by,cy))));
        for (int j = top; j <= bottom; j++) {
            float dy = j+.5f-y;
            for (int i = left; i <= right; i++) {
                float dx = i+.5f-x;
                float wb = (dx*cy-dy*cx)/area, wc = (dy*bx-dx*by)/area, wa = 1-wb-wc;
                if (wa < 0 || wb < 0 || wc < 0) continue;
                int at = j*width+i;
                float distance = z + wb*bz + wc*cz;
                if (distance <= depth[at]) continue;
                int argb = 0xffc7d6e5;
                if (tex != null) {
                    float u = uv[2*a]*wa + uv[2*b]*wb + uv[2*c]*wc;
                    float v = uv[2*a+1]*wa + uv[2*b+1]*wb + uv[2*c+1]*wc;
                    int tx = (int)((u-Math.floor(u))*tex.getWidth()) % tex.getWidth();
                    int ty = (int)((v-Math.floor(v))*tex.getHeight()) % tex.getHeight();
                    argb = tex.getRGB(tx,ty);
                    if ((argb >>> 24) < 64) continue;
                }
                depth[at] = distance;
                pixels[at] = 0xff000000 | (int)((argb >> 16 & 255)*light) << 16
                        | (int)((argb >> 8 & 255)*light) << 8 | (int)((argb & 255)*light);
            }
        }
    }
}
