package io.nekohasekai.sagernet.fmt.tsubasa;

import androidx.annotation.NonNull;
import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;
import org.jetbrains.annotations.NotNull;
import io.nekohasekai.sagernet.fmt.AbstractBean;
import io.nekohasekai.sagernet.fmt.KryoConverters;

/** Tsubasa UDP FEC tunnel profile. Persisted inside the existing configBean
 *  column (ConfigBean type=2, config=JSON) so the Room schema is unchanged. */
public class TsubasaBean extends AbstractBean {
    public String password;
    public Boolean fec;
    public Boolean obfs;
    public Integer paths;
    /** JSON object with remaining engine fields from the import link. */
    public String extra;
    public String portRange;
    public Integer portHopSeconds;

    @Override
    public void initializeDefaultValues() {
        if (serverPort == null) serverPort = 15300;
        super.initializeDefaultValues();
        if (password == null) password = "";
        if (fec == null) fec = true;
        if (obfs == null) obfs = false;
        if (paths == null || paths < 1) paths = 4;
        if (extra == null) extra = "";
        if (portRange == null) portRange = "";
        if (portHopSeconds == null) portHopSeconds = 0;
    }

    @Override
    public void serialize(ByteBufferOutput output) {
        output.writeInt(1);
        super.serialize(output);
        output.writeString(password);
        output.writeBoolean(fec);
        output.writeBoolean(obfs);
        output.writeInt(paths);
        output.writeString(extra);
        output.writeString(portRange == null ? "" : portRange);
        output.writeInt(portHopSeconds == null ? 0 : portHopSeconds);
    }

    @Override
    public void deserialize(ByteBufferInput input) {
        int version = input.readInt();
        super.deserialize(input);
        password = input.readString();
        fec = input.readBoolean();
        obfs = input.readBoolean();
        paths = input.readInt();
        extra = input.readString();
        portRange = version >= 1 ? input.readString() : "";
        portHopSeconds = version >= 1 ? input.readInt() : 0;
    }

    @Override
    public boolean canTCPing() { return false; }
    @Override
    public boolean canMapping() { return false; }

    @NotNull
    @Override
    public TsubasaBean clone() {
        return KryoConverters.deserialize(new TsubasaBean(), KryoConverters.serialize(this));
    }

    public static final Creator<TsubasaBean> CREATOR = new CREATOR<TsubasaBean>() {
        @NonNull @Override public TsubasaBean newInstance() { return new TsubasaBean(); }
        @Override public TsubasaBean[] newArray(int size) { return new TsubasaBean[size]; }
    };
}
