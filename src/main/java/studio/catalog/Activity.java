package studio.catalog;

import com.baomidou.mybatisplus.annotation.*;
import java.time.LocalDateTime;

@TableName("studio_activity")
public class Activity {
    @TableId public Long id;
    public String title;
    public Integer stock;
    public LocalDateTime startsAt;
    public LocalDateTime endsAt;
    public Integer credits;
    public Long version;
}
