package app.pagebud;

import android.content.Context;
import android.graphics.*;
import android.view.View;

/** A small set of line icons on a shared 24-unit grid. */
final class Mark extends View {
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final String glyph;
    private final int tint;
    Mark(Context context, String glyph, int tint) {
        super(context);
        this.glyph = glyph;
        this.tint = tint;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    void line(Canvas c,float... pairs) {
        path.rewind(); path.moveTo(pairs[0],pairs[1]);
        for(int i=2;i<pairs.length;i+=2) path.lineTo(pairs[i],pairs[i+1]);
        c.drawPath(path,pen);
    }
    @Override protected void onDraw(Canvas c) {
        float scale=Math.min(getWidth(),getHeight())/24f;
        c.save(); c.translate((getWidth()-24*scale)/2,(getHeight()-24*scale)/2); c.scale(scale,scale);
        pen.setColor(tint); pen.setStyle(Paint.Style.STROKE); pen.setStrokeWidth(2f);
        pen.setStrokeJoin(Paint.Join.ROUND); pen.setStrokeCap(Paint.Cap.ROUND);
        switch(glyph) {
            case "handle":
                for (int x=9;x<=15;x+=6) for (int y=6;y<=18;y+=6) c.drawPoint(x,y,pen);
                break;
            case "undo": line(c,9,4,4,9,9,14); line(c,4,9,14,9);
                c.drawArc(10,9,20,19,-90,180,false,pen); break;
            case "redo": line(c,15,4,20,9,15,14); line(c,20,9,10,9);
                c.drawArc(4,9,14,19,-90,-180,false,pen); break;
            case "rotate": c.drawArc(5,5,19,19,-85,295,false,pen); line(c,12,2,16,5,12,8); break;
            case "duplicate": c.drawRoundRect(8,8,20,21,2,2,pen); line(c,15,5,15,3,4,3,4,16,5,16); break;
            case "delete": line(c,4,7,20,7); line(c,7,7,8,20,16,20,17,7); line(c,9,4,15,4); break;
            case "export": line(c,12,15,12,3,7,8); line(c,12,3,17,8); line(c,4,14,4,20,20,20,20,14); break;
            case "select": c.drawRoundRect(3,3,21,21,4,4,pen); line(c,7,12,10,15,17,8); break;
            case "clear": line(c,6,6,18,18); line(c,18,6,6,18); break;
            case "add": line(c,12,4,12,20); line(c,4,12,20,12); break;
            case "back": line(c,19,12,5,12,12,5); line(c,5,12,12,19); break;
            case "share":
                line(c,7,11,16,6); line(c,7,13,16,18);
                c.drawCircle(5,12,2.3f,pen); c.drawCircle(18,5,2.3f,pen); c.drawCircle(18,19,2.3f,pen);
                break;
            case "previous": line(c,14,6,8,12,14,18); break;
            case "next": line(c,10,6,16,12,10,18); break;
            case "menu":
                for (int y=6;y<=18;y+=6) line(c,4,y,20,y);
                break;
            case "grip":
                line(c,9,7,12,4,15,7); line(c,9,17,12,20,15,17);
                break;
            case "zoom": c.drawCircle(10,10,6,pen); line(c,15,15,20,20); line(c,7.5f,10,12.5f,10);
                line(c,10,7.5f,10,12.5f); break;
            case "shutter":
                pen.setStrokeWidth(1f); c.drawCircle(12,12,10,pen);
                pen.setStyle(Paint.Style.FILL); c.drawCircle(12,12,7.5f,pen); break;
            case "flash": line(c,13,2,5,13,11,13,10,22,19,10,13,10,13,2); break;
            case "batch":
                c.drawRoundRect(7,7,20,21,2,2,pen); line(c,16,3,4,3,4,17); break;
            case "scan":
                line(c,4,8,4,4,8,4); line(c,16,4,20,4,20,8);
                line(c,20,16,20,20,16,20); line(c,8,20,4,20,4,16);
                break;
            case "expand": line(c,4,9,4,4,9,4); line(c,15,4,20,4,20,9);
                line(c,20,15,20,20,15,20); line(c,9,20,4,20,4,15); break;
            case "collapse": line(c,4,9,9,9,9,4); line(c,15,4,15,9,20,9);
                line(c,20,15,15,15,15,20); line(c,9,20,9,15,4,15); break;
            case "merge":
                line(c,4,4,4,9,12,14,12,21); line(c,20,4,20,9,12,14);
                line(c,8.5f,17.5f,12,21,15.5f,17.5f); break;
            case "image":
                c.drawRoundRect(3,4,21,20,2,2,pen); c.drawCircle(8,9,1.4f,pen);
                line(c,4,17,9,13,12,15,16,10,21,15); break;
            case "pdf-image":
                c.drawRoundRect(3,5,21,20,2,2,pen);
                c.drawCircle(8,10,1.3f,pen); line(c,4,18,10,13,13,16,17,11,20,14); break;
            case "protect":
            case "unlock":
                c.drawRoundRect(5,10,19,21,2,2,pen);
                if ("protect".equals(glyph)) c.drawArc(8,3,16,11,180,180,false,pen);
                else c.drawArc(8,3,16,11,175,145,false,pen);
                line(c,8,7,8,10); line(c,12,14,12,17); break;
            case "number":
                line(c,10,4,6,20); line(c,18,4,14,20);
                line(c,5,9,20,9); line(c,4,15,19,15); break;
            case "crop":
                line(c,7,3,7,17,21,17); line(c,3,7,17,7,17,21); break;
            case "organize":
                c.drawRoundRect(3,3,11,12,1.2f,1.2f,pen); c.drawRoundRect(14,3,21,9,1.2f,1.2f,pen);
                c.drawRoundRect(3,15,11,21,1.2f,1.2f,pen); c.drawRoundRect(14,12,21,21,1.2f,1.2f,pen); break;
            case "split":
                line(c,12,21,12,14,5,8,5,3); line(c,2,6,5,3,8,6);
                line(c,12,14,19,8,19,3); line(c,16,6,19,3,22,6); break;
            case "compress":
                line(c,3,3,9,9,4,9); line(c,9,9,9,4);
                line(c,21,21,15,15,20,15); line(c,15,15,15,20);
                line(c,14,3,19,3,21,5,21,10); line(c,3,14,3,19,5,21,10,21); break;
            case "viewer":
                line(c,3,5,7,4,12,6,17,4,21,5,21,19,17,18,12,20,7,18,3,19,3,5); line(c,12,6,12,20); break;
            case "theme":
                c.drawCircle(12,12,8,pen); pen.setStyle(Paint.Style.FILL); c.drawArc(4,4,20,20,90,180,true,pen); break;
            case "chevron": line(c,9,6,15,12,9,18); break;
        }
        c.restore();
    }
}
