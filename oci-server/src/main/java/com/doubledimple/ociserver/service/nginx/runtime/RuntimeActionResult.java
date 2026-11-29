package com.doubledimple.ociserver.service.nginx.runtime;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class RuntimeActionResult {
    private boolean ok;
    private String output;
}
