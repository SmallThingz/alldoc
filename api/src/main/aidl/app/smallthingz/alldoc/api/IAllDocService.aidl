package app.smallthingz.alldoc.api;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import app.smallthingz.alldoc.api.IAllDocSession;
import app.smallthingz.alldoc.api.IAllDocCallback;

interface IAllDocService {
    int version();
    IAllDocSession open(in ParcelFileDescriptor input, String name, String mime, String password,
                        IAllDocCallback callback);
    IAllDocSession openForPreview(in ParcelFileDescriptor input, String name, String mime, String password,
                                  IAllDocCallback callback);
    Bundle capabilities();
}
